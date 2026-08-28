package org.firstinspires.ftc.teamcode.util;

import com.qualcomm.robotcore.hardware.VoltageSensor;
import com.qualcomm.robotcore.util.Range;
import org.firstinspires.ftc.robotcore.external.Telemetry;

/**
 * Adaptive voltage compensation system for FTC TeleOp.
 *
 * Reads the Control Hub's voltage sensor every loop cycle, maintains a rolling
 * average and sag trend, and scales motor/servo outputs so the robot behaves
 * consistently regardless of battery state.
 */
public class VoltageCompensator {

    /**
     * Drive curve shaping options for drive power compensation.
     */
    public enum DriveCurve {
        /** Direct linear pass-through without input shaping. */
        LINEAR,
        /** Cubic curve blending cubic response with linear output for fine low-speed control. */
        CUBIC,
        /** Exponential response curve for smooth acceleration feel. */
        EXPONENTIAL
    }

    // ── Named constants & Default tuning parameters ──────────────────────

    /** Default battery voltage we design around (fresh 12V lead-acid). */
    public static final double DEFAULT_NOMINAL_VOLTAGE = 12.0;

    /** Default voltage below which brownout protection caps powers (10.5V). */
    public static final double DEFAULT_BROWNOUT_THRESHOLD = 10.5;

    /** Default absolute max multiplier for motor power (1.4). */
    public static final double DEFAULT_MAX_SAG_COMPENSATION = 1.4;

    /** Default maximum compensation cap for continuous-rotation servos (1.15). */
    public static final double DEFAULT_MAX_SERVO_COMPENSATION = 1.15;

    /** Default gain for predictive trend correction (0.08). */
    public static final double DEFAULT_TREND_CORRECTION_GAIN = 0.08;

    /** Default brownout power scale factor (0.5). */
    public static final double DEFAULT_BROWNOUT_CAP = 0.5;

    /** Number of raw samples in the smoothing circular buffer. */
    private static final int ROLLING_WINDOW_SIZE = 20;

    /**
     * Number of smoothed samples for trend linear regression.
     * At ~30 Hz loop rate this covers ~3.3 seconds.
     */
    private static final int TREND_WINDOW_SIZE = 100;

    // ── Tunable Configuration Properties ──────────────────────────────────

    private double nominalVoltage = DEFAULT_NOMINAL_VOLTAGE;
    private double brownoutThreshold = DEFAULT_BROWNOUT_THRESHOLD;
    private double maxSagCompensation = DEFAULT_MAX_SAG_COMPENSATION;
    private double maxServoCompensation = DEFAULT_MAX_SERVO_COMPENSATION;
    private double trendCorrectionGain = DEFAULT_TREND_CORRECTION_GAIN;
    private double brownoutCap = DEFAULT_BROWNOUT_CAP;
    private DriveCurve driveCurve = DriveCurve.CUBIC;

    // ── Circular buffer state ─────────────────────────────────────────────

    private final double[] rollingBuffer;
    private int rollingHead;
    private int rollingCount;

    private final double[] trendBuffer;
    private int trendHead;
    private int trendCount;

    // ── Internal state & Battery Statistics ───────────────────────────────

    private double rawVoltage;
    private double smoothedVoltage;
    private double trendSlope;
    private double compensationFactor;
    private boolean brownoutActive;

    private double minVoltage;
    private double maxVoltage;
    private long sampleCount;

    /**
     * Default constructor with CUBIC drive curve shaping enabled.
     */
    public VoltageCompensator() {
        this(DriveCurve.CUBIC);
    }

    /**
     * Legacy boolean constructor for backwards compatibility.
     *
     * @param applyDriveCurve true for CUBIC drive curve shaping, false for LINEAR.
     */
    public VoltageCompensator(boolean applyDriveCurve) {
        this(applyDriveCurve ? DriveCurve.CUBIC : DriveCurve.LINEAR);
    }

    /**
     * Constructor specifying drive curve shaping mode.
     *
     * @param driveCurve shaping mode for drive commands.
     */
    public VoltageCompensator(DriveCurve driveCurve) {
        setDriveCurve(driveCurve);

        rollingBuffer = new double[ROLLING_WINDOW_SIZE];
        rollingHead = 0;
        rollingCount = 0;

        trendBuffer = new double[TREND_WINDOW_SIZE];
        trendHead = 0;
        trendCount = 0;

        rawVoltage = nominalVoltage;
        smoothedVoltage = nominalVoltage;
        trendSlope = 0.0;
        compensationFactor = 1.0;
        brownoutActive = false;

        minVoltage = Double.MAX_VALUE;
        maxVoltage = -Double.MAX_VALUE;
        sampleCount = 0;
    }

    // ── Getters and Setters for Tunable Parameters ────────────────────────

    public double getNominalVoltage() { return nominalVoltage; }
    public void setNominalVoltage(double nominalVoltage) {
        if (nominalVoltage <= 0) {
            throw new IllegalArgumentException("Nominal voltage must be positive");
        }
        this.nominalVoltage = nominalVoltage;
    }

    public double getBrownoutThreshold() { return brownoutThreshold; }
    public void setBrownoutThreshold(double brownoutThreshold) {
        if (brownoutThreshold <= 0) {
            throw new IllegalArgumentException("Brownout threshold must be positive");
        }
        this.brownoutThreshold = brownoutThreshold;
    }

    public double getMaxSagCompensation() { return maxSagCompensation; }
    public void setMaxSagCompensation(double maxSagCompensation) {
        if (maxSagCompensation < 1.0) {
            throw new IllegalArgumentException("Max sag compensation must be >= 1.0");
        }
        this.maxSagCompensation = maxSagCompensation;
    }

    public double getMaxServoCompensation() { return maxServoCompensation; }
    public void setMaxServoCompensation(double maxServoCompensation) {
        if (maxServoCompensation < 1.0) {
            throw new IllegalArgumentException("Max servo compensation must be >= 1.0");
        }
        this.maxServoCompensation = maxServoCompensation;
    }

    public double getTrendCorrectionGain() { return trendCorrectionGain; }
    public void setTrendCorrectionGain(double gain) {
        if (gain < 0) {
            throw new IllegalArgumentException("Trend correction gain must be non-negative");
        }
        this.trendCorrectionGain = gain;
    }

    public double getBrownoutCap() { return brownoutCap; }
    public void setBrownoutCap(double brownoutCap) {
        if (brownoutCap < 0.0 || brownoutCap > 1.0) {
            throw new IllegalArgumentException("Brownout cap must be between 0.0 and 1.0");
        }
        this.brownoutCap = brownoutCap;
    }

    public DriveCurve getDriveCurve() { return driveCurve; }
    public final void setDriveCurve(DriveCurve driveCurve) {
        if (driveCurve == null) {
            throw new IllegalArgumentException("Drive curve cannot be null");
        }
        this.driveCurve = driveCurve;
    }

    // ── Update Logic ──────────────────────────────────────────────────────

    /**
     * Call once per loop cycle FIRST, before any compensate*() calls.
     * Reads the hardware voltage sensor and updates all internal state.
     * Telemetry warnings for brownout are sent via the (optional) overload.
     */
    public void update(VoltageSensor sensor) {
        update(sensor, null);
    }

    /**
     * Like {@link #update(VoltageSensor)} but also logs brownout warnings
     * and sensor-missing warnings to the provided Telemetry instance.
     */
    public void update(VoltageSensor sensor, Telemetry telemetry) {
        double vRead = nominalVoltage;

        if (sensor == null) {
            if (telemetry != null) {
                telemetry.addData("WARNING", "No voltage sensor found — compensation disabled");
            }
        } else {
            vRead = sensor.getVoltage();
        }

        this.rawVoltage = vRead;
        this.sampleCount++;

        // Track min and max raw voltage statistics
        if (vRead < minVoltage) {
            minVoltage = vRead;
        }
        if (vRead > maxVoltage) {
            maxVoltage = vRead;
        }

        // ── Rolling average ───────────────────────────────────────────────
        // On the very first reading fill every buffer slot so there is no
        // cold-start ramp-up artifact where the average slowly climbs.
        if (rollingCount == 0) {
            for (int i = 0; i < ROLLING_WINDOW_SIZE; i++) {
                rollingBuffer[i] = vRead;
            }
            rollingHead = 0;
            rollingCount = ROLLING_WINDOW_SIZE;
        }

        rollingBuffer[rollingHead] = vRead;
        rollingHead = (rollingHead + 1) % ROLLING_WINDOW_SIZE;

        double sum = 0.0;
        for (int i = 0; i < ROLLING_WINDOW_SIZE; i++) {
            sum += rollingBuffer[i];
        }
        smoothedVoltage = sum / ROLLING_WINDOW_SIZE;

        // ── Trend buffer (stores smoothed values, not raw) ────────────────
        trendBuffer[trendHead] = smoothedVoltage;
        trendHead = (trendHead + 1) % TREND_WINDOW_SIZE;
        if (trendCount < TREND_WINDOW_SIZE) {
            trendCount++;
        }

        // ── Linear regression slope (V/sec) ──────────────────────────────
        trendSlope = computeLinearRegressionSlope(trendBuffer, trendHead, trendCount);

        // ── Compensation factor ───────────────────────────────────────────
        // Base: scale power inversely with voltage so torque stays constant.
        // Trend correction: if voltage is dropping, add a small extra boost
        // pre-emptively so the driver never feels the sag.
        compensationFactor = nominalVoltage / smoothedVoltage + (-trendSlope * trendCorrectionGain);
        compensationFactor = Range.clip(compensationFactor, 1.0, maxSagCompensation);

        // ── Brownout detection ────────────────────────────────────────────
        brownoutActive = smoothedVoltage < brownoutThreshold;
        if (brownoutActive && telemetry != null) {
            telemetry.addData("BROWNOUT", "Voltage %.2fV below threshold! Motors capped at %.0f%%",
                              smoothedVoltage, brownoutCap * 100);
        }
    }

    /**
     * Shaped drive power with voltage compensation.
     * Applies drive curve shaping before compensating based on configured {@link DriveCurve}.
     *
     * @param rawPower gamepad stick value in [-1.0, 1.0]
     * @return compensated power in [-1.0, 1.0]
     */
    public double compensateDrive(double rawPower) {
        double power = rawPower;

        switch (driveCurve) {
            case CUBIC:
                power = Math.pow(rawPower, 3) * 0.3 + rawPower * 0.7;
                break;
            case EXPONENTIAL:
                power = Math.signum(rawPower) * (Math.exp(Math.abs(rawPower)) - 1.0) / (Math.E - 1.0);
                break;
            case LINEAR:
            default:
                break;
        }

        double compensated = power * compensationFactor;

        if (brownoutActive) {
            compensated *= brownoutCap;
        }

        return Range.clip(compensated, -1.0, 1.0);
    }

    /**
     * Voltage-compensated power for non-drive DC motors (arm, lift, intake…).
     * Same full compensation as drive but without the drive curve shaping.
     *
     * @param rawPower desired motor power in [-1.0, 1.0]
     * @return compensated power in [-1.0, 1.0]
     */
    public double compensateMotor(double rawPower) {
        double compensated = rawPower * compensationFactor;

        if (brownoutActive) {
            compensated *= brownoutCap;
        }

        return Range.clip(compensated, -1.0, 1.0);
    }

    /**
     * Compensation for continuous-rotation servos.
     * Uses a narrower compensation cap (maxServoCompensation)
     * because position servos jitter when over-driven.  Regular (non-CR)
     * servos should NOT be compensated at all — their internal PID handles
     * voltage variation internally.
     *
     * @param rawPower desired servo power in [-1.0, 1.0]
     * @return compensated power in [-1.0, 1.0]
     */
    public double compensateServo(double rawPower) {
        double servoFactor = Range.clip(compensationFactor, 1.0, maxServoCompensation);
        double compensated = rawPower * servoFactor;

        if (brownoutActive) {
            compensated *= brownoutCap;
        }

        return Range.clip(compensated, -1.0, 1.0);
    }

    /**
     * Resets all internal state (buffers, smoothed voltage, trend, brownout, statistics).
     * Call when re-initializing the OpMode (e.g. between TeleOp restarts)
     * so stale readings from a previous run don't carry over.
     */
    public void reset() {
        rollingHead = 0;
        rollingCount = 0;
        trendHead = 0;
        trendCount = 0;
        rawVoltage = nominalVoltage;
        smoothedVoltage = nominalVoltage;
        trendSlope = 0.0;
        compensationFactor = 1.0;
        brownoutActive = false;
        minVoltage = Double.MAX_VALUE;
        maxVoltage = -Double.MAX_VALUE;
        sampleCount = 0;
    }

    // ── Telemetry and Statistics helpers ─────────────────────────────────

    /** Returns the most recent raw voltage reading (V). */
    public double getRawVoltage() { return rawVoltage; }

    /** Returns the current smoothed voltage (V). */
    public double getVoltage() { return smoothedVoltage; }

    /** Returns the voltage trend (V/sec); negative means sagging. */
    public double getTrend() { return trendSlope; }

    /** Returns the current compensation multiplier [1.0 … maxSagCompensation]. */
    public double getCompensationFactor() { return compensationFactor; }

    /** Returns true when brownout protection is active. */
    public boolean isBrownoutProtected() { return brownoutActive; }

    /** Returns minimum raw voltage recorded since initialization or reset. */
    public double getMinVoltage() { return sampleCount > 0 ? minVoltage : nominalVoltage; }

    /** Returns maximum raw voltage recorded since initialization or reset. */
    public double getMaxVoltage() { return sampleCount > 0 ? maxVoltage : nominalVoltage; }

    /** Returns total number of voltage samples processed since initialization or reset. */
    public long getSampleCount() { return sampleCount; }

    /**
     * Writes standard voltage compensator metrics to the provided Telemetry instance.
     *
     * @param telemetry Telemetry instance to update
     */
    public void logTelemetry(Telemetry telemetry) {
        if (telemetry == null) return;
        telemetry.addData("Voltage (raw)",    "%.2f V", rawVoltage);
        telemetry.addData("Voltage (smoothed)","%.2f V", smoothedVoltage);
        telemetry.addData("Voltage (min/max)", "%.2f V / %.2f V", getMinVoltage(), getMaxVoltage());
        telemetry.addData("Trend",            "%.2f V/sec", trendSlope);
        telemetry.addData("Comp factor",      "%.2fx", compensationFactor);
        telemetry.addData("Brownout",         brownoutActive ? "YES" : "NO");
    }

    // ── Private helpers ───────────────────────────────────────────────────

    /**
     * Ordinary least-squares linear regression over a circular buffer of
     * equally-spaced time samples.  Returns slope in V/sec assuming ~30 Hz
     * sample rate.
     */
    private double computeLinearRegressionSlope(double[] buffer, int head, int count) {
        if (count < 2) {
            return 0.0;
        }

        int n = count;
        double sumX = 0.0, sumY = 0.0, sumXY = 0.0, sumXX = 0.0;

        for (int i = 0; i < n; i++) {
            double x = i; // sample index = time
            int idx = (head - n + 1 + i) % TREND_WINDOW_SIZE;
            if (idx < 0) {
                idx += TREND_WINDOW_SIZE;
            }
            double y = buffer[idx];

            sumX  += x;
            sumY  += y;
            sumXY += x * y;
            sumXX += x * x;
        }

        double denom = n * sumXX - sumX * sumX;
        if (Math.abs(denom) < 1e-10) {
            return 0.0;
        }

        double slopePerSample = (n * sumXY - sumX * sumY) / denom;

        // Convert from V/sample to V/sec assuming ~30 Hz loop rate.
        // Teams with faster loops should adjust this constant.
        double SAMPLES_PER_SECOND = 30.0;
        return slopePerSample * SAMPLES_PER_SECOND;
    }
}
