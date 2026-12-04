package com.local.o2test_client;

import android.graphics.Typeface;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import androidx.appcompat.app.AppCompatActivity;

import org.json.JSONObject;

import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.InterfaceAddress;
import java.net.NetworkInterface;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Enumeration;
import java.util.LinkedHashSet;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;

public class MainActivity_client extends AppCompatActivity {
    private static final int BACKGROUND_COLOR = 0xFF1E222A;
    private static final int STATUS_BG_COLOR = 0xFF262B35;
    private static final int LOG_BG_COLOR = 0xFF181C23;

    // Стандартный период цикла вдох/выдох по умолчанию: 12 с (~0.0833 Гц), соотношение 1/1 (50/50)
    private static final long DEFAULT_CYCLE_DURATION_MS = 12_000L;
    private static final String DEFAULT_BREATH_RATIO = "1/1";
    private static final float CLIENT_PHASE_LEAD_OFFSET = 0.0f;

    // Параметры UDP-синхронизации, обнаружения мастера и контроля таймаута при активной трансляции
    private static final int UDP_LISTEN_PORT = 45678;
    private static final int UDP_DISCOVERY_PORT = 45679;
    private static final int UDP_SOCKET_TIMEOUT_MS = 500;
    private static final int UDP_BUFFER_SIZE = 4096;
    private static final long UDP_THREAD_JOIN_MS = 300L;
    private static final long DISCOVERY_INTERVAL_MS = 1500L;
    private static final long PACKET_LOSS_TIMEOUT_MS = 2500L;
    private static final long WATCHDOG_CHECK_INTERVAL_MS = 500L;

    // Коэффициент сглаживания тренда ошибки (мс/с)
    private static final double DRIFT_SMOOTHING_ALPHA = 0.25;
    private static final double MIN_DRIFT_DT_SEC = 0.02;

    // Порог разницы фаз и число подряд согласованных пакетов для перехода на внутренние часы + коррекцию
    private static final float LOCK_PHASE_TOLERANCE = 0.015f;
    private static final int REQUIRED_LOCK_SAMPLES = 4;

    private enum SyncStage {
        START_ON_SYNC,
        PULLING_TO_CLOCK,
        INTERNAL_CLOCK_WITH_CORRECTION
    }

    private BreatheAnimationView_client breatheView;
    private MasterClock_client masterClockClient;
    private TextView tvStatusLine1;
    private TextView tvStatusLine2;
    private TextView tvStatusLine3;
    private ScrollView logScrollView;
    private TextView tvLog;

    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final ExecutorService discoveryExecutor = Executors.newSingleThreadExecutor();
    private final SessionTelemetryState telemetryState = new SessionTelemetryState();
    private final SimpleDateFormat logTimeFormat = new SimpleDateFormat("HH:mm:ss.SSS", Locale.US);

    private final AtomicBoolean udpRunning = new AtomicBoolean(false);
    private final AtomicBoolean screenActive = new AtomicBoolean(false);
    private Thread udpReceiverThread;
    private DatagramSocket udpSocket;

    // Состояние расчёта мгновенной ошибки (errorSec) и тренда (drift, мс/с)
    private boolean hasPrevErrorSample = false;
    private double prevErrorSec = 0.0;
    private long prevErrorElapsedMs = 0L;
    private boolean hasSmoothedDrift = false;
    private double smoothedDriftMsPerSec = 0.0;
    private String currentErrorFormatted = "--";
    private String currentDriftFormatted = "--";

    // Состояние поэтапного перехода: старт на синхронизации -> подтягивание -> внутренние часы + коррекция
    private SyncStage syncStage = SyncStage.START_ON_SYNC;
    private int withinToleranceCount = 0;

    private final Runnable discoverySenderRunnable = new Runnable() {
        @Override
        public void run() {
            if (!screenActive.get()) {
                return;
            }
            sendDiscoveryHelloAsync();
            mainHandler.postDelayed(this, DISCOVERY_INTERVAL_MS);
        }
    };

    private final Runnable sessionWatchdogRunnable = new Runnable() {
        @Override
        public void run() {
            if (!screenActive.get()) {
                return;
            }
            checkPacketTimeout();
            mainHandler.postDelayed(this, WATCHDOG_CHECK_INTERVAL_MS);
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        buildUiLayout();
        initMasterClockClient();
        resetErrorAndDriftMetrics();
        resetSyncStageState();
        refreshStatusLines();
        appendLog("[SYNC] Ожидание трансляции мастера на порту " + UDP_LISTEN_PORT);
    }

    private void initMasterClockClient() {
        masterClockClient = new MasterClock_client(phase -> {
            if (!screenActive.get()) {
                return;
            }
            if (!telemetryState.modulationActive) {
                return;
            }
            // На этапе внутренних часов (и после захвата) MasterClock_client ведёт фазу пейсера непрерывно
            if (syncStage == SyncStage.INTERNAL_CLOCK_WITH_CORRECTION || syncStage == SyncStage.PULLING_TO_CLOCK) {
                telemetryState.phase = phase;
                if (breatheView != null) {
                    breatheView.updatePhaseExternal(phase);
                }
                refreshStatusLines();
            }
        });
        masterClockClient.setPhaseLeadOffset(CLIENT_PHASE_LEAD_OFFSET);
        masterClockClient.setBaseDurationMs(Math.round(telemetryState.periodSec * 1000L));
    }

    private void buildUiLayout() {
        float density = getResources().getDisplayMetrics().density;

        LinearLayout rootLayout = new LinearLayout(this);
        rootLayout.setOrientation(LinearLayout.VERTICAL);
        rootLayout.setLayoutParams(new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
        ));
        rootLayout.setBackgroundColor(BACKGROUND_COLOR);
        int padH = Math.round(12 * density);
        int padV = Math.round(8 * density);
        rootLayout.setPadding(padH, padV, padH, padV);

        // 1. Верхний 3-строчный статусный блок
        LinearLayout statusContainer = new LinearLayout(this);
        statusContainer.setOrientation(LinearLayout.VERTICAL);
        LinearLayout.LayoutParams statusParams = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
        );
        statusContainer.setLayoutParams(statusParams);
        statusContainer.setBackgroundColor(STATUS_BG_COLOR);
        int stPad = Math.round(8 * density);
        statusContainer.setPadding(stPad, stPad, stPad, stPad);

        tvStatusLine1 = createStatusLineView(density);
        tvStatusLine2 = createStatusLineView(density);
        tvStatusLine3 = createStatusLineView(density);

        statusContainer.addView(tvStatusLine1);
        statusContainer.addView(tvStatusLine2);
        statusContainer.addView(tvStatusLine3);
        rootLayout.addView(statusContainer);

        // 2. Центральный блок — пейсер
        FrameLayout pacerContainer = new FrameLayout(this);
        LinearLayout.LayoutParams pacerContainerParams = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                0,
                1.0f
        );
        pacerContainerParams.topMargin = Math.round(8 * density);
        pacerContainerParams.bottomMargin = Math.round(8 * density);
        pacerContainer.setLayoutParams(pacerContainerParams);

        breatheView = new BreatheAnimationView_client(this);
        FrameLayout.LayoutParams viewParams = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.CENTER
        );
        breatheView.setLayoutParams(viewParams);
        breatheView.setBreathRatio(telemetryState.breathRatio);
        breatheView.stopMonitoring();

        pacerContainer.addView(breatheView);
        rootLayout.addView(pacerContainer);

        // 3. Нижний блок — компактный прокручиваемый лог
        logScrollView = new ScrollView(this);
        int logHeightPx = Math.round(115 * density);
        LinearLayout.LayoutParams logScrollParams = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                logHeightPx
        );
        logScrollView.setLayoutParams(logScrollParams);
        logScrollView.setBackgroundColor(LOG_BG_COLOR);
        logScrollView.setFillViewport(true);

        tvLog = new TextView(this);
        tvLog.setLayoutParams(new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
        ));
        int logPad = Math.round(6 * density);
        tvLog.setPadding(logPad, logPad, logPad, logPad);
        tvLog.setTextColor(0xFFB8C2D4);
        tvLog.setTypeface(Typeface.MONOSPACE);
        tvLog.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f);
        tvLog.setGravity(Gravity.START | Gravity.TOP);

        logScrollView.addView(tvLog);
        rootLayout.addView(logScrollView);

        setContentView(rootLayout);
    }

    private TextView createStatusLineView(float density) {
        TextView tv = new TextView(this);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
        );
        lp.bottomMargin = Math.round(2 * density);
        tv.setLayoutParams(lp);
        tv.setTextColor(0xFFE6ECF5);
        tv.setTypeface(Typeface.MONOSPACE);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f);
        tv.setSingleLine(true);
        tv.setGravity(Gravity.START | Gravity.CENTER_VERTICAL);
        return tv;
    }

    @Override
    protected void onResume() {
        super.onResume();
        screenActive.set(true);
        if (breatheView != null) {
            breatheView.setBreathRatio(telemetryState.breathRatio);
            if (!telemetryState.modulationActive) {
                breatheView.stopMonitoring();
            }
        }
        if (masterClockClient != null) {
            masterClockClient.setPhaseLeadOffset(CLIENT_PHASE_LEAD_OFFSET);
            masterClockClient.setBaseDurationMs(Math.round(telemetryState.periodSec * 1000L));
            if (!telemetryState.modulationActive && masterClockClient.isRunning()) {
                masterClockClient.stop();
            }
        }
        startUdpReceiver();
        sendDiscoveryHelloAsync();

        mainHandler.removeCallbacks(discoverySenderRunnable);
        mainHandler.postDelayed(discoverySenderRunnable, DISCOVERY_INTERVAL_MS);

        mainHandler.removeCallbacks(sessionWatchdogRunnable);
        mainHandler.postDelayed(sessionWatchdogRunnable, WATCHDOG_CHECK_INTERVAL_MS);
    }

    @Override
    protected void onPause() {
        super.onPause();
        screenActive.set(false);
        mainHandler.removeCallbacks(discoverySenderRunnable);
        mainHandler.removeCallbacks(sessionWatchdogRunnable);
        stopClockSafely();
        stopUdpReceiver();
    }

    @Override
    protected void onDestroy() {
        super.onDestroy();
        screenActive.set(false);
        mainHandler.removeCallbacksAndMessages(null);
        stopClockSafely();
        stopUdpReceiver();
        discoveryExecutor.shutdownNow();
        if (breatheView != null) {
            breatheView.stopMonitoring();
        }
    }

    private void stopClockSafely() {
        if (masterClockClient != null && masterClockClient.isRunning()) {
            masterClockClient.stop();
        }
    }

    private void resetSyncStageState() {
        syncStage = SyncStage.START_ON_SYNC;
        withinToleranceCount = 0;
    }

    /**
     * Отправляет короткий пакет обнаружения на порт мастера (UDP_DISCOVERY_PORT) по локальным broadcast-адресам
     * и 255.255.255.255, чтобы мастер динамически добавил IP клиента без перекомпиляции.
     */
    private void sendDiscoveryHelloAsync() {
        if (discoveryExecutor.isShutdown()) {
            return;
        }
        discoveryExecutor.execute(() -> {
            try {
                byte[] payload = "{\"type\":\"client_hello\"}".getBytes(StandardCharsets.UTF_8);
                Set<InetAddress> targets = collectClientDiscoveryTargets();
                if (targets.isEmpty()) {
                    return;
                }
                try (DatagramSocket socket = new DatagramSocket()) {
                    socket.setBroadcast(true);
                    for (InetAddress target : targets) {
                        try {
                            DatagramPacket packet = new DatagramPacket(
                                    payload,
                                    payload.length,
                                    target,
                                    UDP_DISCOVERY_PORT
                            );
                            socket.send(packet);
                        } catch (Exception ignored) {
                            // Отдельный неактивный интерфейс не должен прерывать отправку по остальным адресам
                        }
                    }
                }
            } catch (Exception ignored) {
            }
        });
    }

    private static Set<InetAddress> collectClientDiscoveryTargets() {
        Set<InetAddress> targets = new LinkedHashSet<>();
        try {
            targets.add(InetAddress.getByName("255.255.255.255"));
        } catch (Exception ignored) {
        }
        try {
            Enumeration<NetworkInterface> interfaces = NetworkInterface.getNetworkInterfaces();
            if (interfaces != null) {
                while (interfaces.hasMoreElements()) {
                    NetworkInterface ni = interfaces.nextElement();
                    if (!ni.isUp() || ni.isLoopback()) {
                        continue;
                    }
                    for (InterfaceAddress ia : ni.getInterfaceAddresses()) {
                        InetAddress broadcast = ia.getBroadcast();
                        if (broadcast != null) {
                            targets.add(broadcast);
                        }
                        InetAddress computed = computeIpv4Broadcast(
                                ia.getAddress(),
                                ia.getNetworkPrefixLength()
                        );
                        if (computed != null) {
                            targets.add(computed);
                        }
                    }
                }
            }
        } catch (Exception ignored) {
        }
        return targets;
    }

    private static InetAddress computeIpv4Broadcast(InetAddress addr, short prefixLength) {
        if (addr == null || prefixLength <= 0 || prefixLength > 32) {
            return null;
        }
        byte[] ipBytes = addr.getAddress();
        if (ipBytes == null || ipBytes.length != 4) {
            return null;
        }
        int mask = (prefixLength == 32) ? 0xFFFFFFFF : (-1 << (32 - prefixLength));
        int ipInt = ((ipBytes[0] & 0xFF) << 24)
                | ((ipBytes[1] & 0xFF) << 16)
                | ((ipBytes[2] & 0xFF) << 8)
                | (ipBytes[3] & 0xFF);
        int broadcastInt = ipInt | (~mask);

        byte[] out = new byte[]{
                (byte) ((broadcastInt >>> 24) & 0xFF),
                (byte) ((broadcastInt >>> 16) & 0xFF),
                (byte) ((broadcastInt >>> 8) & 0xFF),
                (byte) (broadcastInt & 0xFF)
        };
        try {
            return InetAddress.getByAddress(out);
        } catch (Exception e) {
            return null;
        }
    }

    private void startUdpReceiver() {
        if (udpRunning.getAndSet(true)) {
            return;
        }
        closeUdpSocketQuietly();
        udpReceiverThread = new Thread(() -> {
            byte[] buffer = new byte[UDP_BUFFER_SIZE];
            DatagramSocket localSocket = null;
            try {
                localSocket = new DatagramSocket(null);
                localSocket.setReuseAddress(true);
                localSocket.bind(new InetSocketAddress(UDP_LISTEN_PORT));
                localSocket.setSoTimeout(UDP_SOCKET_TIMEOUT_MS);
                udpSocket = localSocket;

                while (udpRunning.get()) {
                    DatagramPacket packet = new DatagramPacket(buffer, buffer.length);
                    try {
                        localSocket.receive(packet);
                        String payload = new String(
                                packet.getData(),
                                packet.getOffset(),
                                packet.getLength(),
                                StandardCharsets.UTF_8
                        ).trim();
                        handleIncomingJsonPayload(payload);
                    } catch (SocketTimeoutException ignored) {
                        // Штатный таймаут чтения для проверки флага udpRunning
                    } catch (Exception ignored) {
                        // Битый или некорректный пакет отбрасывается без остановки потока
                    }
                }
            } catch (Exception e) {
                final String errMsg = e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName();
                mainHandler.post(() -> appendLog("[SYNC] Ошибка UDP-сокета: " + errMsg));
            } finally {
                if (udpSocket == localSocket) {
                    udpSocket = null;
                }
                closeSocketInstance(localSocket);
            }
        }, "O2TestClient-UdpReceiver");
        udpReceiverThread.setDaemon(true);
        udpReceiverThread.start();
    }

    private void stopUdpReceiver() {
        udpRunning.set(false);
        closeUdpSocketQuietly();
        Thread threadToJoin = udpReceiverThread;
        udpReceiverThread = null;
        if (threadToJoin != null) {
            threadToJoin.interrupt();
            if (Thread.currentThread() != threadToJoin) {
                try {
                    threadToJoin.join(UDP_THREAD_JOIN_MS);
                } catch (InterruptedException ignored) {
                    Thread.currentThread().interrupt();
                }
            }
        }
    }

    private void closeUdpSocketQuietly() {
        DatagramSocket socketRef = udpSocket;
        udpSocket = null;
        closeSocketInstance(socketRef);
    }

    private static void closeSocketInstance(DatagramSocket socket) {
        if (socket != null) {
            try {
                socket.disconnect();
            } catch (Exception ignored) {
            }
            try {
                socket.close();
            } catch (Exception ignored) {
            }
        }
    }

    private void handleIncomingJsonPayload(String payload) {
        if (payload == null || payload.isEmpty()) {
            return;
        }
        try {
            JSONObject json = new JSONObject(payload);

            final boolean soloMode = json.optBoolean("soloMode", false);
            final boolean broadcastActive = !soloMode && json.optBoolean("broadcastActive", true);
            final boolean modulationActive = broadcastActive && json.optBoolean("modulationActive", false);

            float rawPhase = (float) json.optDouble("phase", telemetryState.phase);
            final float normalizedPhase = wrapPhase01(rawPhase);

            final String ratio = normalizeRatio(json.optString("ratio", telemetryState.breathRatio));
            double rawPeriod = json.optDouble("periodSec", telemetryState.periodSec);
            final float periodSec = (rawPeriod > 0.05 && !Double.isNaN(rawPeriod) && !Double.isInfinite(rawPeriod))
                    ? (float) rawPeriod
                    : telemetryState.periodSec;

            final long masterElapsedMs = json.optLong("masterElapsedMs", -1L);

            String modeCandidate = json.optString("modeName", "");
            if (modeCandidate.isEmpty()) {
                modeCandidate = json.optString("workoutMode", telemetryState.modeName);
            }
            final String modeName = modeCandidate;

            int blockIdxCandidate = json.optInt("blockIndex", -1);
            if (blockIdxCandidate < 0) {
                blockIdxCandidate = json.optInt("blockNumber", telemetryState.blockIndex);
            }
            final int blockIndex = blockIdxCandidate;
            final int blockTotal = json.optInt("blockTotal", telemetryState.blockTotal);

            final boolean isPstiPhase = json.optBoolean("isPstiPhase", false);
            String phaseModeCandidate = json.optString("phaseMode", "");
            if (phaseModeCandidate.isEmpty()) {
                phaseModeCandidate = isPstiPhase ? "Тест PSTI" : "Тренировка";
            }
            final String phaseMode = phaseModeCandidate;

            final Double phim = parseOptionalDouble(json, "phim", "Phm");
            final Double lfHf = parseOptionalDouble(json, "lfHfRatio", "lfHf50");
            final Double tp = parseOptionalDouble(json, "totalPower", "tp");
            final Double ia = parseOptionalDouble(json, "stressIndex", "ia");
            final Double psti = parseOptionalDouble(json, "pstiScore", "psti");

            final long nowElapsedMs = SystemClock.elapsedRealtime();

            mainHandler.post(() -> applyTelemetryUpdate(
                    nowElapsedMs,
                    masterElapsedMs,
                    broadcastActive,
                    modulationActive,
                    normalizedPhase,
                    ratio,
                    periodSec,
                    modeName,
                    blockIndex,
                    blockTotal,
                    phaseMode,
                    phim,
                    lfHf,
                    tp,
                    ia,
                    psti
            ));
        } catch (Exception ignored) {
            // Невалидный JSON игнорируется
        }
    }

    private static Double parseOptionalDouble(JSONObject json, String primaryKey, String secondaryKey) {
        if (json.has(primaryKey) && !json.isNull(primaryKey)) {
            double v = json.optDouble(primaryKey, Double.NaN);
            if (!Double.isNaN(v) && !Double.isInfinite(v)) {
                return v;
            }
        }
        if (secondaryKey != null && json.has(secondaryKey) && !json.isNull(secondaryKey)) {
            double v = json.optDouble(secondaryKey, Double.NaN);
            if (!Double.isNaN(v) && !Double.isInfinite(v)) {
                return v;
            }
        }
        return null;
    }

    private void applyTelemetryUpdate(
            long nowElapsedMs,
            long masterElapsedMs,
            boolean broadcastActive,
            boolean modulationActive,
            float phase,
            String ratio,
            float periodSec,
            String modeName,
            int blockIndex,
            int blockTotal,
            String phaseMode,
            Double phim,
            Double lfHf,
            Double tp,
            Double ia,
            Double psti
    ) {
        if (!broadcastActive) {
            boolean wasActive = telemetryState.sessionActive || telemetryState.broadcastActive;
            enterStandbyMode(false, wasActive ? "[SYNC] Трансляция отключена мастером. Ожидание." : null);
            return;
        }

        boolean wasStandby = !telemetryState.broadcastActive;
        boolean periodChanged = Math.abs(periodSec - telemetryState.periodSec) > 1e-4f;

        telemetryState.sessionActive = true;
        telemetryState.broadcastActive = true;
        telemetryState.modulationActive = modulationActive;
        telemetryState.lastPacketElapsedMs = nowElapsedMs;
        telemetryState.breathRatio = ratio;
        telemetryState.periodSec = periodSec;
        telemetryState.modeName = modeName;
        telemetryState.blockIndex = blockIndex;
        telemetryState.blockTotal = blockTotal;
        telemetryState.phaseMode = phaseMode;

        if (phim != null) telemetryState.phim = phim;
        if (lfHf != null) telemetryState.lfHf = lfHf;
        if (tp != null) telemetryState.tp = tp;
        if (ia != null) telemetryState.ia = ia;
        if (psti != null) telemetryState.psti = psti;

        if (wasStandby) {
            appendLog("[SYNC] Поток трансляции активен.");
        }

        if (breatheView != null) {
            breatheView.setBreathRatio(ratio);
        }

        if (modulationActive) {
            long durationMs = Math.round(periodSec * 1000L);
            if (masterClockClient != null) {
                masterClockClient.setPhaseLeadOffset(CLIENT_PHASE_LEAD_OFFSET);
                masterClockClient.setBaseDurationMs(durationMs);
            }

            if (syncStage == SyncStage.START_ON_SYNC || (masterClockClient != null && !masterClockClient.isRunning())) {
                // 1. Старт на сигналах синхронизации + запуск MasterClock_client от принятой фазы
                telemetryState.phase = phase;
                if (breatheView != null) {
                    breatheView.updatePhaseExternal(phase);
                }
                if (masterClockClient != null) {
                    masterClockClient.start(phase);
                }
                syncStage = SyncStage.PULLING_TO_CLOCK;
                withinToleranceCount = 0;
            } else {
                // 2. Обсчёт разницы сдвига фаз между сигналом синхронизации и MasterClock_client
                float clockPhase = (masterClockClient != null && masterClockClient.isRunning())
                        ? wrapPhase01(masterClockClient.getCurrentPhaseValue())
                        : wrapPhase01(telemetryState.phase);
                double diffCycles = wrapSignedHalf(phase - clockPhase);
                float absDiffCycles = (float) Math.abs(diffCycles);

                if (periodChanged && masterClockClient != null) {
                    masterClockClient.setPhaseDirect(phase);
                    telemetryState.phase = phase;
                    if (breatheView != null) {
                        breatheView.updatePhaseExternal(phase);
                    }
                    withinToleranceCount = 0;
                    syncStage = SyncStage.PULLING_TO_CLOCK;
                } else if (syncStage == SyncStage.PULLING_TO_CLOCK) {
                    // Подтягивание к фазе синхронизации с минимальными порогами первого этапа
                    if (masterClockClient != null) {
                        masterClockClient.adjustPhase(phase);
                        telemetryState.phase = wrapPhase01(masterClockClient.getCurrentPhaseValue());
                    } else {
                        telemetryState.phase = phase;
                    }
                    if (breatheView != null) {
                        breatheView.updatePhaseExternal(telemetryState.phase);
                    }

                    if (absDiffCycles <= LOCK_PHASE_TOLERANCE) {
                        withinToleranceCount++;
                        if (withinToleranceCount >= REQUIRED_LOCK_SAMPLES) {
                            syncStage = SyncStage.INTERNAL_CLOCK_WITH_CORRECTION;
                        }
                    } else {
                        withinToleranceCount = 0;
                    }
                } else {
                    // 3. Внутренние часы ведут фазу; входящая синхронизация работает только для коррекции
                    if (masterClockClient != null) {
                        if (absDiffCycles > LOCK_PHASE_TOLERANCE) {
                            masterClockClient.adjustPhase(phase);
                            withinToleranceCount = 0;
                        }
                        telemetryState.phase = wrapPhase01(masterClockClient.getCurrentPhaseValue());
                    } else {
                        telemetryState.phase = phase;
                    }
                    if (breatheView != null) {
                        breatheView.updatePhaseExternal(telemetryState.phase);
                    }
                }
            }

            updateErrorAndDrift(nowElapsedMs, masterElapsedMs, phase, periodSec);
        } else {
            stopClockSafely();
            resetSyncStageState();
            telemetryState.phase = 0f;
            if (breatheView != null) {
                breatheView.stopMonitoring();
            }
            resetErrorAndDriftMetrics();
        }

        refreshStatusLines();
    }

    private void updateErrorAndDrift(long nowElapsedMs, long masterElapsedMs, float receivedPhase, float periodSec) {
        if (periodSec <= 0.05f) {
            resetErrorAndDriftMetrics();
            return;
        }

        double ageSec = 0.0;
        if (masterElapsedMs > 0L && nowElapsedMs >= masterElapsedMs) {
            ageSec = Math.min((nowElapsedMs - masterElapsedMs) / 1000.0, 10.0);
        }

        double expectedMasterPhase = wrapPhase01((float) (receivedPhase + ageSec / periodSec));
        // На клиенте фаза ведомая относительно опорной фазы мастера; кратчайшая циклическая разность [-0.5 .. +0.5]
        double diffCycles = wrapSignedHalf(telemetryState.phase - expectedMasterPhase);
        double errorSec = diffCycles * periodSec;

        if (hasPrevErrorSample && nowElapsedMs > prevErrorElapsedMs) {
            double dtSec = (nowElapsedMs - prevErrorElapsedMs) / 1000.0;
            if (dtSec >= MIN_DRIFT_DT_SEC && dtSec <= 5.0) {
                double instantDriftMsPerSec = ((errorSec - prevErrorSec) / dtSec) * 1000.0;
                if (!hasSmoothedDrift) {
                    smoothedDriftMsPerSec = instantDriftMsPerSec;
                    hasSmoothedDrift = true;
                } else {
                    smoothedDriftMsPerSec = DRIFT_SMOOTHING_ALPHA * instantDriftMsPerSec
                            + (1.0 - DRIFT_SMOOTHING_ALPHA) * smoothedDriftMsPerSec;
                }
                currentDriftFormatted = formatSignedOneDecimal(smoothedDriftMsPerSec) + "ms/s";
            }
        }

        prevErrorSec = errorSec;
        prevErrorElapsedMs = nowElapsedMs;
        hasPrevErrorSample = true;
        currentErrorFormatted = formatSignedTwoDecimals(errorSec) + "s";
    }

    private void resetErrorAndDriftMetrics() {
        hasPrevErrorSample = false;
        prevErrorSec = 0.0;
        prevErrorElapsedMs = 0L;
        hasSmoothedDrift = false;
        smoothedDriftMsPerSec = 0.0;
        currentErrorFormatted = "--";
        currentDriftFormatted = "--";
    }

    private void checkPacketTimeout() {
        if (!telemetryState.sessionActive || !telemetryState.broadcastActive) {
            return;
        }
        long elapsedSinceLastPacket = SystemClock.elapsedRealtime() - telemetryState.lastPacketElapsedMs;
        if (elapsedSinceLastPacket >= PACKET_LOSS_TIMEOUT_MS) {
            enterStandbyMode(false, String.format(
                    Locale.US,
                    "[SYNC] Сигнал трансляции потерян (>%.1f с). Переход в ожидание.",
                    PACKET_LOSS_TIMEOUT_MS / 1000.0
            ));
        }
    }

    private void enterStandbyMode(boolean preserveMetrics, String logMessage) {
        stopClockSafely();
        resetSyncStageState();
        telemetryState.sessionActive = false;
        telemetryState.broadcastActive = false;
        telemetryState.modulationActive = false;
        telemetryState.phase = 0f;
        telemetryState.phaseMode = "Ожидание";

        if (!preserveMetrics) {
            telemetryState.modeName = "";
            telemetryState.blockIndex = 0;
            telemetryState.blockTotal = 0;
            telemetryState.phim = null;
            telemetryState.lfHf = null;
            telemetryState.tp = null;
            telemetryState.ia = null;
            telemetryState.psti = null;
        }

        resetErrorAndDriftMetrics();

        if (breatheView != null) {
            breatheView.stopMonitoring();
        }

        refreshStatusLines();

        if (logMessage != null && !logMessage.isEmpty()) {
            appendLog(logMessage);
        }
    }

    private void refreshStatusLines() {
        if (tvStatusLine1 == null || tvStatusLine2 == null || tvStatusLine3 == null) {
            return;
        }

        String modeText = (telemetryState.modeName != null && !telemetryState.modeName.isEmpty())
                ? telemetryState.modeName : "--";
        String blockText = (telemetryState.blockIndex > 0 && telemetryState.blockTotal > 0)
                ? (telemetryState.blockIndex + "/" + telemetryState.blockTotal) : "--/--";
        String phaseModeText = (telemetryState.phaseMode != null && !telemetryState.phaseMode.isEmpty())
                ? telemetryState.phaseMode : (telemetryState.modulationActive ? "Тренировка" : "Ожидание");

        tvStatusLine1.setText(String.format(
                Locale.US,
                "mode: %s | block: %s | phaseMode: %s",
                modeText, blockText, phaseModeText
        ));

        tvStatusLine2.setText(String.format(
                Locale.US,
                "Phm: %s | LF/HF: %s | TP: %s | IA: %s | PSTI: %s",
                formatMetric(telemetryState.phim, "%.2f", ""),
                formatMetric(telemetryState.lfHf, "%.2f", ""),
                formatMetric(telemetryState.tp, "%.0f", " ms²"),
                formatMetric(telemetryState.ia, "%.0f", "%"),
                formatMetric(telemetryState.psti, "%.1f", "%")
        ));

        float phaseToShow = telemetryState.modulationActive ? wrapPhase01(telemetryState.phase) : 0f;
        tvStatusLine3.setText(String.format(
                Locale.US,
                "phase: %.2f | err: %s | drift: %s",
                phaseToShow,
                currentErrorFormatted,
                currentDriftFormatted
        ));
    }

    private static String formatMetric(Double val, String pattern, String suffix) {
        if (val == null || Double.isNaN(val) || Double.isInfinite(val)) {
            return "--";
        }
        return String.format(Locale.US, pattern, val) + suffix;
    }

    private static String formatSignedTwoDecimals(double value) {
        if (Math.abs(value) < 0.005) {
            return "0.00";
        }
        return String.format(Locale.US, "%+.2f", value);
    }

    private static String formatSignedOneDecimal(double value) {
        if (Math.abs(value) < 0.05) {
            return "0.0";
        }
        return String.format(Locale.US, "%+.1f", value);
    }

    private void appendLog(String message) {
        if (tvLog == null || message == null) {
            return;
        }
        String stamp = logTimeFormat.format(new Date());
        String line = "[" + stamp + "] " + message + "\n";
        tvLog.append(line);
        if (logScrollView != null) {
            logScrollView.post(() -> logScrollView.fullScroll(View.FOCUS_DOWN));
        }
    }

    private static float wrapPhase01(float rawPhase) {
        float p = rawPhase % 1.0f;
        if (p < 0f) {
            p += 1.0f;
        }
        return p;
    }

    private static double wrapSignedHalf(double delta) {
        double d = (delta + 0.5) % 1.0;
        if (d < 0.0) {
            d += 1.0;
        }
        return d - 0.5;
    }

    private static String normalizeRatio(String ratio) {
        if (ratio != null && "1/2".equals(ratio.trim())) {
            return "1/2";
        }
        return DEFAULT_BREATH_RATIO;
    }

    public static final class SessionTelemetryState {
        public boolean sessionActive = false;
        public boolean broadcastActive = false;
        public boolean modulationActive = false;
        public long lastPacketElapsedMs = 0L;

        public float phase = 0f;
        public String breathRatio = DEFAULT_BREATH_RATIO;
        public float periodSec = DEFAULT_CYCLE_DURATION_MS / 1000.0f;

        public String modeName = "";
        public int blockIndex = 0;
        public int blockTotal = 0;
        public String phaseMode = "Ожидание";

        public Double phim = null;
        public Double lfHf = null;
        public Double tp = null;
        public Double ia = null;
        public Double psti = null;
    }
}
