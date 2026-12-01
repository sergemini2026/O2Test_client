package com.local.o2test_client;

import android.app.AlertDialog;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.view.Gravity;
import android.view.ViewGroup;
import android.widget.FrameLayout;

import androidx.appcompat.app.AppCompatActivity;

import org.json.JSONObject;

import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicBoolean;

public class MainActivity extends AppCompatActivity {
    private static final int BACKGROUND_COLOR = 0xFF1E222A;

    // Стандартный период цикла вдох/выдох по умолчанию: 12 с (~0.0833 Гц), соотношение 1/1 (50/50)
    private static final long TEST_CYCLE_DURATION_MS = 12_000L;
    private static final String DEFAULT_BREATH_RATIO = "1/1";
    private static final long FRAME_INTERVAL_MS = 16L;

    // Параметры UDP-синхронизации и контроля таймаута при активной трансляции
    private static final int UDP_LISTEN_PORT = 45678;
    private static final int UDP_SOCKET_TIMEOUT_MS = 500;
    private static final int UDP_BUFFER_SIZE = 2048;
    private static final long PACKET_LOSS_TIMEOUT_MS = 2500L;
    private static final long WATCHDOG_CHECK_INTERVAL_MS = 500L;

    private BreatheAnimationView breatheView;
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final SessionTelemetryState telemetryState = new SessionTelemetryState();

    private final AtomicBoolean udpRunning = new AtomicBoolean(false);
    private Thread udpReceiverThread;
    private DatagramSocket udpSocket;
    private AlertDialog stopSessionDialog;

    private boolean localTestEnabled = true;
    private long localCycleOriginElapsedMs = 0L;

    private final Runnable localPacerRunnable = new Runnable() {
        @Override
        public void run() {
            if (!localTestEnabled || breatheView == null) {
                return;
            }
            long now = SystemClock.elapsedRealtime();
            long elapsedInCycle = (now - localCycleOriginElapsedMs) % TEST_CYCLE_DURATION_MS;
            if (elapsedInCycle < 0L) {
                elapsedInCycle += TEST_CYCLE_DURATION_MS;
            }
            float phase = (float) elapsedInCycle / (float) TEST_CYCLE_DURATION_MS;
            telemetryState.periodSec = TEST_CYCLE_DURATION_MS / 1000.0f;
            telemetryState.phase = phase;
            breatheView.updatePhaseExternal(phase);
            mainHandler.postDelayed(this, FRAME_INTERVAL_MS);
        }
    };

    private final Runnable sessionWatchdogRunnable = new Runnable() {
        @Override
        public void run() {
            checkPacketTimeout();
            mainHandler.postDelayed(this, WATCHDOG_CHECK_INTERVAL_MS);
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        FrameLayout rootLayout = new FrameLayout(this);
        rootLayout.setLayoutParams(new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
        ));
        rootLayout.setBackgroundColor(BACKGROUND_COLOR);

        breatheView = new BreatheAnimationView(this);
        FrameLayout.LayoutParams viewParams = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
                Gravity.CENTER
        );
        breatheView.setLayoutParams(viewParams);
        breatheView.setBreathRatio(telemetryState.breathRatio);

        rootLayout.addView(breatheView);
        setContentView(rootLayout);
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (breatheView != null) {
            breatheView.setBreathRatio(DEFAULT_BREATH_RATIO);
        }
        startUdpReceiver();
        mainHandler.removeCallbacks(sessionWatchdogRunnable);
        mainHandler.postDelayed(sessionWatchdogRunnable, WATCHDOG_CHECK_INTERVAL_MS);

        if (localTestEnabled) {
            startLocalTestPacer();
        }
    }

    @Override
    protected void onPause() {
        super.onPause();
        stopLocalTestPacer();
        mainHandler.removeCallbacks(sessionWatchdogRunnable);
        stopUdpReceiver();
        dismissStopDialogIfShowing();
    }

    @Override
    protected void onDestroy() {
        super.onDestroy();
        stopLocalTestPacer();
        mainHandler.removeCallbacksAndMessages(null);
        stopUdpReceiver();
        dismissStopDialogIfShowing();
        if (breatheView != null) {
            breatheView.stopMonitoring();
        }
    }

    private void startLocalTestPacer() {
        localCycleOriginElapsedMs = SystemClock.elapsedRealtime();
        telemetryState.breathRatio = DEFAULT_BREATH_RATIO;
        telemetryState.periodSec = TEST_CYCLE_DURATION_MS / 1000.0f;
        if (breatheView != null) {
            breatheView.setBreathRatio(DEFAULT_BREATH_RATIO);
        }
        mainHandler.removeCallbacks(localPacerRunnable);
        mainHandler.post(localPacerRunnable);
    }

    private void stopLocalTestPacer() {
        mainHandler.removeCallbacks(localPacerRunnable);
    }

    private void startUdpReceiver() {
        if (udpRunning.getAndSet(true)) {
            return;
        }
        udpReceiverThread = new Thread(() -> {
            byte[] buffer = new byte[UDP_BUFFER_SIZE];
            try {
                udpSocket = new DatagramSocket(UDP_LISTEN_PORT);
                udpSocket.setSoTimeout(UDP_SOCKET_TIMEOUT_MS);

                while (udpRunning.get()) {
                    DatagramPacket packet = new DatagramPacket(buffer, buffer.length);
                    try {
                        udpSocket.receive(packet);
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
            } catch (Exception ignored) {
                // Ошибка открытия/чтения сокета не роняет процесс
            } finally {
                closeUdpSocketQuietly();
            }
        }, "O2TestClient-UdpReceiver");
        udpReceiverThread.setDaemon(true);
        udpReceiverThread.start();
    }

    private void stopUdpReceiver() {
        udpRunning.set(false);
        closeUdpSocketQuietly();
        if (udpReceiverThread != null) {
            udpReceiverThread.interrupt();
            udpReceiverThread = null;
        }
    }

    private void closeUdpSocketQuietly() {
        if (udpSocket != null) {
            try {
                udpSocket.close();
            } catch (Exception ignored) {
            }
            udpSocket = null;
        }
    }

    private void handleIncomingJsonPayload(String payload) {
        if (payload == null || payload.isEmpty()) {
            return;
        }
        try {
            JSONObject json = new JSONObject(payload);

            // Ожидаемые поля трансляции и синхронизации:
            // broadcastActive (boolean), soloMode (boolean), modulationActive (boolean),
            // phase (double/float [0..1)), ratio ("1/1" | "1/2"), periodSec (double/float),
            // modeName (String), blockIndex (int), blockTotal (int), phaseMode (String), dumpRemainingSec (long)
            final boolean soloMode = json.optBoolean("soloMode", false);
            final boolean broadcastActive = !soloMode && json.optBoolean("broadcastActive", true);
            final boolean modulationActive = broadcastActive && json.optBoolean("modulationActive", false);

            float rawPhase = (float) json.optDouble("phase", telemetryState.phase);
            float wrappedPhase = rawPhase % 1.0f;
            if (wrappedPhase < 0f) {
                wrappedPhase += 1.0f;
            }
            final float normalizedPhase = wrappedPhase;

            final String ratio = normalizeRatio(json.optString("ratio", telemetryState.breathRatio));
            final float periodSec = (float) json.optDouble("periodSec", telemetryState.periodSec);
            final String modeName = json.optString("modeName", telemetryState.modeName);
            final int blockIndex = json.optInt("blockIndex", telemetryState.blockIndex);
            final int blockTotal = json.optInt("blockTotal", telemetryState.blockTotal);
            final String phaseMode = json.optString("phaseMode", telemetryState.phaseMode);
            final long dumpRemainingSec = json.optLong("dumpRemainingSec", telemetryState.dumpRemainingSec);
            final JSONObject extraObj = json.optJSONObject("extra");
            final String extraTelemetryJson = extraObj != null ? extraObj.toString() : telemetryState.extraTelemetryJson;

            final long now = SystemClock.elapsedRealtime();

            mainHandler.post(() -> applyTelemetryUpdate(
                    now,
                    broadcastActive,
                    modulationActive,
                    normalizedPhase,
                    ratio,
                    periodSec,
                    modeName,
                    blockIndex,
                    blockTotal,
                    phaseMode,
                    dumpRemainingSec,
                    extraTelemetryJson
            ));
        } catch (Exception ignored) {
            // Невалидный JSON игнорируется
        }
    }

    private void applyTelemetryUpdate(
            long packetElapsedMs,
            boolean broadcastActive,
            boolean modulationActive,
            float phase,
            String ratio,
            float periodSec,
            String modeName,
            int blockIndex,
            int blockTotal,
            String phaseMode,
            long dumpRemainingSec,
            String extraTelemetryJson
    ) {
        if (!broadcastActive) {
            boolean wasSessionActive = telemetryState.sessionActive;
            telemetryState.broadcastActive = false;
            telemetryState.modulationActive = false;
            telemetryState.sessionActive = false;
            if (wasSessionActive) {
                triggerBroadcastStoppedDialog();
            } else if (breatheView != null && !localTestEnabled) {
                breatheView.stopMonitoring();
            }
            return;
        }

        // Активный поток трансляции от мастера отключает локальный тестовый генератор
        if (localTestEnabled) {
            localTestEnabled = false;
            stopLocalTestPacer();
        }

        telemetryState.sessionActive = true;
        telemetryState.broadcastActive = true;
        telemetryState.modulationActive = modulationActive;
        telemetryState.lastPacketElapsedMs = packetElapsedMs;
        telemetryState.stopDialogShown = false;
        telemetryState.phase = phase;
        telemetryState.breathRatio = ratio;
        telemetryState.periodSec = periodSec;
        telemetryState.modeName = modeName;
        telemetryState.blockIndex = blockIndex;
        telemetryState.blockTotal = blockTotal;
        telemetryState.phaseMode = phaseMode;
        telemetryState.dumpRemainingSec = dumpRemainingSec;
        telemetryState.extraTelemetryJson = extraTelemetryJson;

        if (breatheView != null) {
            breatheView.setBreathRatio(ratio);
            if (modulationActive) {
                breatheView.updatePhaseExternal(phase);
            } else {
                breatheView.stopMonitoring();
            }
        }
    }

    private void checkPacketTimeout() {
        if (!telemetryState.sessionActive || !telemetryState.broadcastActive) {
            return;
        }
        long elapsedSinceLastPacket = SystemClock.elapsedRealtime() - telemetryState.lastPacketElapsedMs;
        if (elapsedSinceLastPacket >= PACKET_LOSS_TIMEOUT_MS) {
            telemetryState.broadcastActive = false;
            telemetryState.modulationActive = false;
            telemetryState.sessionActive = false;
            triggerBroadcastStoppedDialog();
        }
    }

    private void triggerBroadcastStoppedDialog() {
        if (isFinishing() || isDestroyed()) {
            return;
        }
        if (breatheView != null) {
            breatheView.stopMonitoring();
        }
        if (telemetryState.stopDialogShown) {
            return;
        }
        telemetryState.stopDialogShown = true;

        dismissStopDialogIfShowing();

        stopSessionDialog = new AlertDialog.Builder(this)
                .setTitle("Трансляция остановлена")
                .setMessage("Сигнал трансляции завершён или потерян. Выйти из приложения или продолжить ожидание?")
                .setCancelable(false)
                .setPositiveButton("Продолжить", (dialog, which) -> {
                    telemetryState.sessionActive = false;
                    telemetryState.broadcastActive = false;
                    telemetryState.modulationActive = false;
                    telemetryState.stopDialogShown = false;
                    if (breatheView != null) {
                        breatheView.stopMonitoring();
                    }
                })
                .setNegativeButton("Выход", (dialog, which) -> finish())
                .create();

        stopSessionDialog.show();
    }

    private void dismissStopDialogIfShowing() {
        if (stopSessionDialog != null) {
            try {
                if (stopSessionDialog.isShowing()) {
                    stopSessionDialog.dismiss();
                }
            } catch (Exception ignored) {
            }
            stopSessionDialog = null;
        }
    }

    private static String normalizeRatio(String ratio) {
        if (ratio != null && "1/2".equals(ratio.trim())) {
            return "1/2";
        }
        return DEFAULT_BREATH_RATIO;
    }

    /**
     * Модель состояния сессии с заделом на расширение телеметрии под AR-очки
     * (режим, блок тренировочной фазы, тип фазы, остаток дампа и доп. данные).
     */
    public static final class SessionTelemetryState {
        public boolean sessionActive = false;
        public boolean broadcastActive = false;
        public boolean modulationActive = false;
        public long lastPacketElapsedMs = 0L;
        public boolean stopDialogShown = false;

        public float phase = 0f;
        public String breathRatio = DEFAULT_BREATH_RATIO;
        public float periodSec = TEST_CYCLE_DURATION_MS / 1000.0f;

        // Поля статуса для будущего вывода на AR-очки
        public String modeName = "";
        public int blockIndex = 0;
        public int blockTotal = 0;
        public String phaseMode = "";
        public long dumpRemainingSec = 0L;

        // Резерв под дополнительные данные (например, сводка/точки графиков)
        public String extraTelemetryJson = null;
    }
}
