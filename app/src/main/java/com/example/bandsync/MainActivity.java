package com.example.bandsync;

import android.Manifest;
import android.app.Activity;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothGatt;
import android.bluetooth.BluetoothGattCallback;
import android.bluetooth.BluetoothGattCharacteristic;
import android.bluetooth.BluetoothGattDescriptor;
import android.bluetooth.BluetoothGattService;
import android.bluetooth.BluetoothManager;
import android.bluetooth.BluetoothProfile;
import android.bluetooth.le.BluetoothLeScanner;
import android.bluetooth.le.ScanCallback;
import android.bluetooth.le.ScanResult;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.widget.EditText;
import android.widget.TextView;
import androidx.core.content.FileProvider;
import android.widget.Toast;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Calendar;
import java.util.Collections;
import java.util.Comparator;
import java.util.Date;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * BandSync v0.5 —— 全缓存手动采集版
 * 目标：手动一次读回手表内全部缓存（近3天 步数/心率/睡眠 + 原始血压块），
 *       原始包全量落盘 + 尽力解析 + 汇总先行，供"增量上传 + 存量比对"两用。
 *
 * 🔴 承重墙纪律（11-21 读图字段凭空编造的教训）：
 *   1. D1 历史回包有两份互斥协议描述（S226固定帧 / APK的TLV流），两种都解析、都标注，
 *      不凭任一文档写死；以原厂 APP 显示值对表为准。
 *   2. B8 血压块内部字段布局开源文档未展开 —— 只原样保留 hex + 长度，标注"待对表"，
 *      绝不臆造收缩压/舒张压的字节偏移。
 *   3. 原始 notify 全量保留，解析层坏了也不丢数据。
 */
public class MainActivity extends Activity {

    // ===== 协议常量（已联网核对：两个独立开源源一致）=====
    static final UUID UUID_SERVICE = UUID.fromString("f0080001-0451-4000-b000-000000000000");
    static final UUID UUID_NOTIFY  = UUID.fromString("f0080002-0451-4000-b000-000000000000"); // 设备->手机
    static final UUID UUID_WRITE   = UUID.fromString("f0080003-0451-4000-b000-000000000000"); // 手机->设备
    static final UUID UUID_CCCD    = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb");

    TextView txtDevices, txtLog;
    BluetoothAdapter btAdapter;
    BluetoothLeScanner scanner;
    BluetoothGatt gatt;
    BluetoothGattCharacteristic writeChar, notifyChar;
    Handler handler = new Handler(Looper.getMainLooper());

    final List<ScanResult> found = new ArrayList<>();
    // 全量原始 notify（hex，保底诊断）—— 任何解析失败都不丢
    final List<String> notifyPackets = new ArrayList<>();
    // 按命令头分类的原始字节（单包汇总命令）
    JSONObject rawSingle = new JSONObject();
    StringBuilder logBuf = new StringBuilder();
    String deviceName = "unknown";

    // ===== 状态机：串行命令队列（Veepoo 协议一次只认一条命令，D1 传输中发别的会 abort）=====
    class Cmd {
        byte[] bytes; String label; String phase; int idleMs;
        boolean isD1, isE0; int day;
        Cmd(byte[] b, String label, String phase, int idleMs, boolean d1, boolean e0, int day) {
            this.bytes = b; this.label = label; this.phase = phase; this.idleMs = idleMs;
            this.isD1 = d1; this.isE0 = e0; this.day = day;
        }
    }
    final List<Cmd> queue = new ArrayList<>();
    int cmdIndex = -1;
    volatile boolean finished = false;
    String currentPhase = "IDLE";
    int currentIdleMs = 1200;

    // 当前批次（D1/E0 各自按天分批收集，靠"当前正在等的命令"归类，不依赖回包 day 字段编码）
    final List<byte[]> curD1 = new ArrayList<>();
    final List<byte[]> curE0 = new ArrayList<>();
    final Map<Integer, List<byte[]>> d1ByDay = new HashMap<>();
    final Map<Integer, List<byte[]>> e0ByDay = new HashMap<>();

    final Runnable idleRun = () -> {
        // 命令链未启动（握手阶段/连接前）时忽略，避免握手回包触发的 idle 与启动延时重复发命令
        if (cmdIndex < 0) return;
        archiveCurrentPhase();
        sendNextCommand();
    };

    // 最近一次同步的结构化数据（供上传）
    JSONObject lastParsed = new JSONObject();
    JSONObject lastPayload = null;
    String lastCacheJson = "";
    String lastJsonFilePath = "";
    EditText edtServer;
    final ExecutorService netExecutor = Executors.newSingleThreadExecutor();

    static final int REQ_PERM = 1001;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_main);
        txtDevices = findViewById(R.id.txtDevices);
        txtLog = findViewById(R.id.txtLog);
        edtServer = findViewById(R.id.edtServer);

        BluetoothManager bm = (BluetoothManager) getSystemService(Context.BLUETOOTH_SERVICE);
        btAdapter = bm != null ? bm.getAdapter() : null;
        if (btAdapter == null) {
            log("❌ 本设备无蓝牙");
        }

        findViewById(R.id.btnScan).setOnClickListener(v -> {
            if (!ensurePerm()) return;
            startScan();
        });
        findViewById(R.id.btnSync).setOnClickListener(v -> {
            if (!ensurePerm()) return;
            connectBestAndSync();
        });
        findViewById(R.id.btnCopy).setOnClickListener(v -> {
            File dir = jsonPath().getParentFile();
            toast("JSON 目录：" + dir.getAbsolutePath());
            log("JSON 目录：" + dir.getAbsolutePath());
            log("本次文件：" + (lastJsonFilePath.isEmpty() ? "(尚未采集)" : lastJsonFilePath));
        });
        findViewById(R.id.btnUpload).setOnClickListener(v -> uploadLast());
        findViewById(R.id.btnShare).setOnClickListener(v -> shareJson());

        log("BandSync v0.5 全缓存版。第一步点「1 扫描」。");
    }

    // ---------- 权限 ----------
    boolean ensurePerm() {
        List<String> need = new ArrayList<>();
        if (Build.VERSION.SDK_INT >= 31) {
            if (checkSelfPermission(Manifest.permission.BLUETOOTH_SCAN) != PackageManager.PERMISSION_GRANTED)
                need.add(Manifest.permission.BLUETOOTH_SCAN);
            if (checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) != PackageManager.PERMISSION_GRANTED)
                need.add(Manifest.permission.BLUETOOTH_CONNECT);
        } else {
            if (checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED)
                need.add(Manifest.permission.ACCESS_FINE_LOCATION);
        }
        if (need.isEmpty()) return true;
        requestPermissions(need.toArray(new String[0]), REQ_PERM);
        return false;
    }

    @Override
    public void onRequestPermissionsResult(int req, String[] perms, int[] grant) {
        super.onRequestPermissionsResult(req, perms, grant);
        if (req == REQ_PERM) {
            boolean ok = grant.length > 0;
            for (int g : grant) if (g != PackageManager.PERMISSION_GRANTED) ok = false;
            log(ok ? "✅ 权限已授予" : "❌ 权限被拒，无法扫描 BLE");
        }
    }

    // ---------- 扫描 ----------
    void startScan() {
        if (btAdapter == null || !btAdapter.isEnabled()) {
            toast("请先打开手机蓝牙");
            return;
        }
        found.clear();
        updateDeviceList("扫描中…");
        log("---- 开始扫描 10 秒 ----");
        scanner = btAdapter.getBluetoothLeScanner();
        if (scanner == null) { log("❌ 无法获取 BLE scanner"); return; }
        scanner.startScan(scanCb);
        handler.postDelayed(() -> {
            try { scanner.stopScan(scanCb); } catch (Exception ignored) {}
            log("---- 扫描结束，共 " + found.size() + " 台 ----");
            renderDevices();
        }, 10000);
    }

    ScanCallback scanCb = new ScanCallback() {
        @Override
        public void onScanResult(int cbType, ScanResult r) {
            for (ScanResult e : found) {
                if (e.getDevice().getAddress().equals(r.getDevice().getAddress())) return;
            }
            found.add(r);
        }
        @Override
        public void onScanFailed(int err) {
            log("❌ 扫描失败 code=" + err);
        }
    };

    void renderDevices() {
        if (found.isEmpty()) {
            updateDeviceList("没扫到设备。确认：①蓝牙开 ②定位/附近设备权限 ③手表点亮唤醒");
            return;
        }
        found.sort((a, b) -> Integer.compare(b.getRssi(), a.getRssi()));
        StringBuilder sb = new StringBuilder("设备列表（信号强→弱）：\n");
        for (int i = 0; i < found.size(); i++) {
            BluetoothDevice d = found.get(i).getDevice();
            String name = d.getName();
            if (name == null || name.isEmpty()) name = "(无名)";
            sb.append(i).append(". ").append(name)
              .append("  [").append(found.get(i).getRssi()).append(" dBm]\n");
        }
        sb.append("\n代码优先连信号最强且像手表的设备。");
        updateDeviceList(sb.toString());
    }

    // ---------- 连接 ----------
    void connectBestAndSync() {
        if (found.isEmpty()) { toast("请先点「1 扫描」"); return; }
        if (gatt != null) { gatt.disconnect(); gatt.close(); gatt = null; }

        handler.removeCallbacks(idleRun);
        notifyPackets.clear();
        rawSingle = new JSONObject();
        lastParsed = new JSONObject();
        lastPayload = null;
        lastCacheJson = "";
        lastJsonFilePath = "";
        curD1.clear(); curE0.clear(); d1ByDay.clear(); e0ByDay.clear();
        queue.clear(); cmdIndex = -1; finished = false; currentPhase = "IDLE";

        int pick = 0;
        for (int i = 0; i < found.size(); i++) {
            String n = String.valueOf(found.get(i).getDevice().getName()).toUpperCase(Locale.US);
            if (n.contains("HBAND") || n.contains("VEEPOO") || n.contains("FB084")
                    || n.contains("S226") || n.contains("WATCH") || n.contains("BAND")) {
                pick = i; break;
            }
        }
        BluetoothDevice dev = found.get(pick).getDevice();
        deviceName = dev.getName() == null ? "unknown" : dev.getName();
        log("---- 连接：" + deviceName + " (" + dev.getAddress() + ") ----");
        gatt = dev.connectGatt(this, false, gattCb);
        log("connectGatt 返回值=" + (gatt == null ? "null ❌" : "有效 ✅"));
    }

    BluetoothGattCallback gattCb = new BluetoothGattCallback() {
        @Override
        public void onConnectionStateChange(BluetoothGatt g, int status, int newState) {
            gatt = g;
            if (newState == BluetoothProfile.STATE_CONNECTED) {
                log("✅ BLE 已连接，开始找服务…");
                g.discoverServices();
            } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                log("已断开 status=" + status);
            }
        }

        @Override
        public void onServicesDiscovered(BluetoothGatt g, int status) {
            gatt = g;
            if (status != BluetoothGatt.GATT_SUCCESS) { log("❌ 发现服务失败 status=" + status); return; }
            boolean hasF008 = false;
            for (BluetoothGattService s : g.getServices()) {
                log("发现服务 UUID=" + s.getUuid());
                if (s.getUuid().equals(UUID_SERVICE)) hasF008 = true;
            }
            if (!hasF008) {
                log("⚠️ 没有 F008 服务 —— 非 Veepoo 协议，本客户端不适用。");
                log("   把服务 UUID 列表发给 AI 换协议。");
                g.disconnect();
                return;
            }
            log("✅ 找到 F008 服务，协议对上。");
            BluetoothGattService svc = g.getService(UUID_SERVICE);
            writeChar = svc.getCharacteristic(UUID_WRITE);
            notifyChar = svc.getCharacteristic(UUID_NOTIFY);
            if (writeChar == null || notifyChar == null) {
                log("❌ F008 服务里没找到 write/notify 特征");
                return;
            }
            log("写特征属性=" + writeChar.getProperties() + "，通知特征属性=" + notifyChar.getProperties());

            boolean localOk = g.setCharacteristicNotification(notifyChar, true);
            log("setCharacteristicNotification=" + localOk);
            BluetoothGattDescriptor cccd = notifyChar.getDescriptor(UUID_CCCD);
            log("CCCD descriptor=" + (cccd == null ? "不存在" : "存在"));
            if (cccd != null) {
                cccd.setValue(BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE);
                boolean wr = g.writeDescriptor(cccd);
                log("writeDescriptor 发起=" + wr + "（等 onDescriptorWrite 回调）");
                if (!wr) log("❌ CCCD 写入发起失败");
            } else {
                log("⚠️ 通知特征没有 CCCD，兜底对写特征开通知");
                g.setCharacteristicNotification(writeChar, true);
                BluetoothGattDescriptor d2 = writeChar.getDescriptor(UUID_CCCD);
                if (d2 != null) {
                    d2.setValue(BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE);
                    log("兜底 writeDescriptor=" + g.writeDescriptor(d2));
                } else {
                    log("❌ 两个特征都没有 CCCD，无法启用 notify");
                }
            }
        }

        @Override
        public void onDescriptorWrite(BluetoothGatt g, BluetoothGattDescriptor d, int status) {
            boolean ok = (status == BluetoothGatt.GATT_SUCCESS);
            log("onDescriptorWrite status=" + status + (ok ? " ✅ notify 已启用" : " ❌ notify 启用失败"));
            startCommands();
        }

        @Override
        public void onCharacteristicWrite(BluetoothGatt g, BluetoothGattCharacteristic c, int status) {
            // Write Command（NO_RESPONSE）无此回调；仅记录，不依赖
        }

        @Override
        public void onCharacteristicChanged(BluetoothGatt g, BluetoothGattCharacteristic c) {
            byte[] v = c.getValue();
            if (v == null || v.length == 0) return;
            String h = hex(v);
            notifyPackets.add(h);

            int head = v[0] & 0xFF;
            if (currentPhase.startsWith("D1:")) {
                curD1.add(v.clone());
                if (curD1.size() <= 2 || curD1.size() % 24 == 0)
                    log("◀ D1[" + currentPhase + "] 收 " + curD1.size() + " 帧  " + h);
            } else if (currentPhase.startsWith("E0:")) {
                curE0.add(v.clone());
                if (curE0.size() <= 2 || curE0.size() % 12 == 0)
                    log("◀ E0[" + currentPhase + "] 收 " + curE0.size() + " 帧  " + h);
            } else {
                log("◀ NOTIFY " + h);
            }
            parseSingleNotify(v);   // 单包汇总命令解析（A1/A0/A8/D8/A7/B8）
            scheduleIdle(currentIdleMs);  // 收到包 → 重置静默计时（多包流不误判结束）
        }
    };

    // ---------- 命令队列（串行 + 静默驱动）----------
    void scheduleIdle(int ms) {
        handler.removeCallbacks(idleRun);
        currentIdleMs = ms;
        handler.postDelayed(idleRun, ms);
    }

    void startCommands() {
        log("---- 握手 → 排队读全缓存（约 15–25 秒，期间勿操作）----");
        buildQueue();
        currentPhase = "HANDSHAKE";
        cmdHandshake();
        // 全局看门狗：90s 强制收尾，防死等
        handler.postDelayed(() -> {
            if (!finished) { log("⚠️ 全局超时 90s，强制收尾"); finishSync(); }
        }, 90000);
        handler.postDelayed(() -> sendNextCommand(), 1400);
    }

    void buildQueue() {
        queue.clear();
        // 单包命令：能力包 / 功能开关 / 电量 / 步数 / 今日统计
        queue.add(new Cmd(cmd20(0xA7), "读能力包 A7", "A7", 1100, false, false, 0));
        queue.add(new Cmd(cmdB8Read(), "读功能开关 B8", "B8", 1100, false, false, 0));
        queue.add(new Cmd(cmd20(0xA0), "读电量 A0", "A0", 1100, false, false, 0));
        queue.add(new Cmd(cmd20(0xA8), "读步数 A8", "A8", 1100, false, false, 0));
        queue.add(new Cmd(cmd20(0xD8), "读今日统计 D8", "D8", 1100, false, false, 0));
        // D1 历史：day 0=今天 1=昨天 2=前天。多包流，静默 1.8s 判该天结束
        queue.add(new Cmd(cmdD1(0), "读历史 D1 day0(今天)", "D1:0", 1800, true, false, 0));
        queue.add(new Cmd(cmdD1(1), "读历史 D1 day1(昨天)", "D1:1", 1800, true, false, 1));
        queue.add(new Cmd(cmdD1(2), "读历史 D1 day2(前天)", "D1:2", 1800, true, false, 2));
        // E0 睡眠：day0=昨晚/今天。多包流，[1]==0 是结束标志
        queue.add(new Cmd(cmdE0(0), "读睡眠 E0 day0", "E0:0", 1800, false, true, 0));
        queue.add(new Cmd(cmdE0(1), "读睡眠 E0 day1", "E0:1", 1800, false, true, 1));
        queue.add(new Cmd(cmdE0(2), "读睡眠 E0 day2", "E0:2", 1800, false, true, 2));
    }

    void sendNextCommand() {
        if (finished) return;
        cmdIndex++;
        if (cmdIndex >= queue.size()) { finishSync(); return; }
        Cmd c = queue.get(cmdIndex);
        currentPhase = c.phase;
        currentIdleMs = c.idleMs;
        if (c.isD1) curD1.clear();
        if (c.isE0) curE0.clear();
        log("▶ [" + (cmdIndex + 1) + "/" + queue.size() + "] " + c.label + "  " + hex(c.bytes));
        writeRaw(c.bytes);
        handler.postDelayed(idleRun, currentIdleMs);
    }

    void archiveCurrentPhase() {
        if (currentPhase.startsWith("D1:")) {
            int day = parseDay(currentPhase);
            d1ByDay.put(day, new ArrayList<>(curD1));
            log("  ✓ 归档 D1 day" + day + "：" + curD1.size() + " 帧");
        } else if (currentPhase.startsWith("E0:")) {
            int day = parseDay(currentPhase);
            e0ByDay.put(day, new ArrayList<>(curE0));
            log("  ✓ 归档 E0 day" + day + "：" + curE0.size() + " 帧");
        }
    }

    int parseDay(String phase) {
        try { return Integer.parseInt(phase.split(":")[1]); } catch (Exception e) { return 0; }
    }

    byte[] cmd20(int head) { byte[] p = new byte[20]; p[0] = (byte) head; return p; }

    // D1: d1 01 00 0N（first=1 从头读，day=N）—— 协议原文两种写法一致
    byte[] cmdD1(int day) {
        byte[] p = cmd20(0xD1); p[1] = 0x01; p[2] = 0x00; p[3] = (byte) day; return p;
    }
    // E0: e0 0N（0=今晚/昨晚）
    byte[] cmdE0(int day) { byte[] p = cmd20(0xE0); p[1] = (byte) day; return p; }
    // B8 读开关: b8 02 + 18 zero —— 协议原文 "Read b8 02 + 18 zero bytes"
    byte[] cmdB8Read() { byte[] p = cmd20(0xB8); p[1] = 0x02; return p; }

    void cmdHandshake() {
        byte[] p = new byte[20];
        p[0] = (byte) 0xA1;
        Calendar c = Calendar.getInstance();
        int year = c.get(Calendar.YEAR);
        p[4] = (byte) ((year >> 8) & 0xFF);
        p[5] = (byte) (year & 0xFF);
        p[6] = (byte) (c.get(Calendar.MONTH) + 1);
        p[7] = (byte) c.get(Calendar.DAY_OF_MONTH);
        p[8] = (byte) c.get(Calendar.HOUR_OF_DAY);
        p[9] = (byte) c.get(Calendar.MINUTE);
        p[10] = (byte) c.get(Calendar.SECOND);
        p[11] = 0x01;
        p[12] = 0x01;
        p[13] = 0x04;
        log("▶ 握手 " + hex(p));
        writeRaw(p);
    }

    void writeRaw(byte[] p) {
        if (gatt == null || writeChar == null) { log("⚠️ 写跳过：gatt/写特征为空"); return; }
        // Veepoo 命令走 Write Command（NO_RESPONSE）
        writeChar.setWriteType(BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE);
        writeChar.setValue(p);
        boolean ok = gatt.writeCharacteristic(writeChar);
        if (!ok) log("⚠️ 写特征失败（可能上次写未完成）");
    }

    // ---------- 单包汇总解析（只解协议明确的字段，不臆造）----------
    void parseSingleNotify(byte[] v) {
        if (v.length < 1) return;
        int head = v[0] & 0xFF;
        String h = hex(v);
        if (head == 0xA1) {
            int status = v.length > 3 ? (v[3] & 0xFF) : -1;
            String[] st = {"校验失败", "校验成功", "设置失败", "设置成功", "读取失败", "读取成功", "校验+时间成功"};
            String s = (status >= 0 && status < st.length) ? st[status] : ("未知status=" + status);
            putSafe("handshake", s);
            log("   ↳ 握手状态：" + s + (status == 1 || status == 3 || status == 6 ? " ✅ 认证通过" : ""));
        } else if (head == 0xA0) {
            int lvl = v.length > 4 ? (v[4] & 0xFF) : -1;
            int b2 = v.length > 2 ? (v[2] & 0xFF) : 0;
            int pct = (b2 & 0x80) != 0 ? (b2 & 0x7F) : -1;
            if (lvl >= 0) putSafe("battery_level", lvl);
            if (pct >= 0) putSafe("battery_pct", pct);
            log("   ↳ 电量：档位=" + lvl + " / 百分比=" + (pct >= 0 ? pct + "%" : "n/a"));
        } else if (head == 0xA8) {
            long steps = be32(v, 1);
            if (steps == 0xFFFFFFFFL) steps = 0;
            putSafe("steps", (int) steps);
            log("   ↳ 步数A8=" + steps);
        } else if (head == 0xA7) {
            putRaw("a7", h);
            log("   ↳ 能力包 A7 原始已存（" + v.length + " 字节）");
        } else if (head == 0xB8) {
            putRaw("b8", h);
            log("   ↳ 功能开关 B8 原始已存：字节4=自动心率? 字节5=自动血压? 值逐一：" + dumpBytes(v));
        } else if (head == 0xD8) {
            putRaw("d8", h);
            log("   ↳ 今日统计 D8 原始已存（布局待对表）：" + h);
        }
        // D1/E0 由批次收集处理，此处不逐包解析
    }

    String dumpBytes(byte[] v) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < v.length; i++) sb.append("[").append(i).append("]=").append(v[i] & 0xFF).append(" ");
        return sb.toString().trim();
    }

    // ---------- 归档收尾 → 解析 → 落 JSON ----------
    void finishSync() {
        if (finished) return;
        finished = true;
        handler.removeCallbacks(idleRun);
        archiveCurrentPhase();

        String ts = new SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(new Date());
        JSONObject root = new JSONObject();
        try {
            // meta
            JSONObject meta = new JSONObject();
            meta.put("device", deviceName);
            meta.put("read_time", ts);
            meta.put("app_version", "0.5");
            meta.put("source", "ble-history-d1");
            root.put("meta", meta);

            // summary（汇总先行）
            JSONObject summary = buildSummary();
            root.put("summary", summary);

            // D1 历史：三种格式都解析、都标注
            JSONObject d1 = new JSONObject();
            for (Map.Entry<Integer, List<byte[]>> e : d1ByDay.entrySet()) {
                JSONObject day = new JSONObject();
                List<byte[]> frames = e.getValue();
                day.put("frame_count", frames.size());
                day.put("formatA_s226_fixed", parseD1FormatA(frames));  // S226 固定帧（无血压）
                day.put("formatB_tlv", parseD1FormatB(frames));          // APK TLV（含 B8 血压块，原样保留）
                day.put("raw_frames", hexArray(frames));
                d1.put("day" + e.getKey(), day);
            }
            root.put("d1_history", d1);

            // 睡眠：按天保留 blob + TLV 扫描
            JSONObject sleep = new JSONObject();
            for (Map.Entry<Integer, List<byte[]>> e : e0ByDay.entrySet()) {
                JSONObject day = new JSONObject();
                List<byte[]> frames = e.getValue();
                day.put("packet_count", frames.size());
                byte[] blob = concatE0(frames);
                day.put("blob_hex", hex(blob));
                day.put("tlv_blocks", scanTlv(blob));
                sleep.put("day" + e.getKey(), day);
            }
            root.put("sleep", sleep);

            // 单包原始 + 全量原始
            root.put("single_raw", rawSingle);
            root.put("raw_notify_all", new JSONArray(notifyPackets));

            // 解析纪律说明（给对表的人看）
            JSONArray notes = new JSONArray();
            notes.put("D1 有两份互斥协议描述：本文件 formatA(S226固定帧) 与 formatB(APK TLV) 均给出，以原厂APP显示对表为准。");
            notes.put("formatA 固定帧内含 步数/心率/卡路里/距离，无血压字段（PROTOCOL.md 原文）。");
            notes.put("formatB 的 B8 血压块只保留 data_hex 与长度；内部字节布局开源文档未展开，禁止臆造收缩压/舒张压偏移，须对表。");
            notes.put("E0 睡眠 classic 为 deep/light 单位×5分钟，V1(protocolType==3) 为 TLV；本文件 blob_hex 原样保留，tlv_blocks 尽力扫描。");
            notes.put("raw_notify_all 为全量原始回包，任何解析失败都可离线重解。");
            root.put("parse_notes", notes);

            lastCacheJson = root.toString(2);
            File jf = jsonPath();
            lastJsonFilePath = jf.getAbsolutePath();
            writeJsonFile(lastCacheJson, jf);

            // 上传 payload（可选，下一步做两用途分流）
            JSONObject p = new JSONObject();
            p.put("device", deviceName);
            p.put("timestamp", ts);
            p.put("notify_count", notifyPackets.size());
            p.put("raw_notify", joinRaw());
            p.put("parsed", lastParsed);
            p.put("cache_json", lastCacheJson);
            p.put("app_version", "0.5");
            lastPayload = p;

            log("✅ 全缓存采集完成：" + notifyPackets.size() + " 个原始包");
            log("   汇总：" + summary.toString());
            log("✅ JSON 已落盘：" + lastJsonFilePath);
            if (notifyPackets.isEmpty()) {
                log("⚠️ 无任何回包：查 H-Band 是否退干净 / 手表点亮 / 密码非0000 / 命令是否写出。");
            }
            toast("采集完成，JSON 已保存");
        } catch (Exception e) {
            log("❌ 组装/落盘失败：" + e.getMessage());
        }
        if (gatt != null) { gatt.disconnect(); gatt.close(); gatt = null; }
    }

    JSONObject buildSummary() {
        JSONObject s = new JSONObject();
        try {
            // 步数：优先 A8（已验证可靠）
            int steps = optInt(lastParsed, "steps", -1);
            s.put("steps_a8", steps);
            // 心率：从 D1 formatA 帧的 hr 字段取 max/min/avg（>0 有效）
            int hmax = -1, hmin = 999, hsum = 0, hcnt = 0;
            for (Map.Entry<Integer, List<byte[]>> e : d1ByDay.entrySet()) {
                for (byte[] v : e.getValue()) {
                    if (v.length < 18 || (v[0] & 0xFF) != 0xD1) continue;
                    int hr = v[17] & 0xFF;
                    if (hr > 20 && hr < 250) { hmax = Math.max(hmax, hr); hmin = Math.min(hmin, hr); hsum += hr; hcnt++; }
                }
            }
            s.put("hr_max", hmax);
            s.put("hr_min", hcnt == 0 ? -1 : hmin);
            s.put("hr_avg", hcnt == 0 ? -1 : Math.round(hsum * 1.0f / hcnt));
            s.put("hr_samples", hcnt);
            s.put("battery_level", optInt(lastParsed, "battery_level", -1));
            s.put("battery_pct", optInt(lastParsed, "battery_pct", -1));
            s.put("bp_note", "血压明细在 formatB 的 B8 块内，布局待对表；汇总血压峰值需 D8/主面板字节布局，未臆造。");
        } catch (Exception ignored) {}
        return s;
    }

    // ===== 解析：D1 格式A（S226 固定帧，PROTOCOL.md 明确表格）=====
    // 每帧 20 字节：[0]=d1 [1..2]=idx(LE) [3..4]=count(LE) [5]=hour|(day<<5) [6..7]=cal(BE)
    // [8..9]=dist(BE) [10..11]=steps(BE) [12..13]=activity(BE) [17]=hr [19]=minute(0,5,..55)
    JSONArray parseD1FormatA(List<byte[]> frames) {
        JSONArray arr = new JSONArray();
        for (byte[] v : frames) {
            if (v.length < 20 || (v[0] & 0xFF) != 0xD1) continue;
            JSONObject o = new JSONObject();
            try {
                o.put("idx", u16le(v, 1));
                o.put("cnt", u16le(v, 3));
                o.put("day_off", (v[5] & 0xE0) >> 5);
                o.put("hour", v[5] & 0x1F);
                o.put("minute", v[19] & 0xFF);
                o.put("steps", u16be(v, 10));
                o.put("calories", u16be(v, 6));
                o.put("distance_m", u16be(v, 8));
                o.put("activity", u16be(v, 12));
                o.put("hr", v[17] & 0xFF);
                o.put("raw", hex(v));
            } catch (Exception ignored) {}
            arr.put(o);
        }
        return arr;
    }

    // ===== 解析：D1 格式B（APK TLV 流，VeePoo doc §5.4）=====
    // 传输层每包 20 字节，payload 起点文档自相矛盾（[4..19] vs 编号占位），两种切片都试，
    // 取扫出合法 TLV 块多的那种。B8 块 data 原样保留，不解析内部字段。
    JSONObject parseD1FormatB(List<byte[]> frames) {
        JSONObject out = new JSONObject();
        try {
            List<byte[]> sorted = new ArrayList<>();
            for (byte[] v : frames) if (v.length >= 2 && (v[0] & 0xFF) == 0xD1) sorted.add(v.clone());
            // 按包号 [1] 排序（升序）
            Collections.sort(sorted, new Comparator<byte[]>() {
                public int compare(byte[] a, byte[] b) { return (a[1] & 0xFF) - (b[1] & 0xFF); }
            });
            int bestStart = 5, bestCount = -1;
            JSONArray bestBlocks = new JSONArray();
            for (int st : new int[]{4, 5, 6}) {
                ByteArrayOutputStream bo = new ByteArrayOutputStream();
                for (byte[] v : sorted) if (v.length > st) bo.write(v, st, v.length - st);
                JSONArray blocks = scanTlv(bo.toByteArray());
                if (blocks.length() > bestCount) { bestCount = blocks.length(); bestStart = st; bestBlocks = blocks; }
            }
            ByteArrayOutputStream bo = new ByteArrayOutputStream();
            for (byte[] v : sorted) if (v.length > bestStart) bo.write(v, bestStart, v.length - bestStart);
            out.put("payload_start", bestStart);
            out.put("blob_hex", hex(bo.toByteArray()));
            out.put("tlv_blocks", bestBlocks);
            out.put("tlv_block_count", bestCount);
        } catch (Exception e) {
            try { out.put("error", e.getMessage()); } catch (Exception ignored) {}
        }
        return out;
    }

    // TLV 扫描：tag(1) | len(1) | data(len)。合法 tag 0xB1..0xBC。
    JSONArray scanTlv(byte[] blob) {
        JSONArray blocks = new JSONArray();
        int i = 0;
        while (i + 2 <= blob.length) {
            int tag = blob[i] & 0xFF;
            int len = blob[i + 1] & 0xFF;
            if (len == 0 || i + 2 + len > blob.length) break;
            if (tag >= 0xB1 && tag <= 0xBC) {
                JSONObject b = new JSONObject();
                try {
                    b.put("tag", String.format("%02X", tag));
                    b.put("len", len);
                    b.put("data_hex", hex(Arrays.copyOfRange(blob, i + 2, i + 2 + len)));
                    if (tag == 0xB8) b.put("note", "血压块：内部布局未文档化，data_hex 原样保留待对表");
                    if (tag == 0xB1) b.put("note", "日期时间块 → TimeBean(Y,M,D,H)");
                    if (tag == 0xB2) b.put("note", "步数块 → steps/distance/cal");
                    if (tag == 0xB4 || tag == 0xB5) b.put("note", "心率块");
                    if (tag == 0xB7) b.put("note", "HRV 块");
                } catch (Exception ignored) {}
                blocks.put(b);
            }
            i += 2 + len;
        }
        return blocks;
    }

    byte[] concatE0(List<byte[]> frames) {
        List<byte[]> sorted = new ArrayList<>();
        for (byte[] v : frames) if (v.length >= 5 && (v[0] & 0xFF) == 0xE0) sorted.add(v.clone());
        // [1]=packet index，0=最后包 → 排到末尾
        Collections.sort(sorted, new Comparator<byte[]>() {
            public int compare(byte[] a, byte[] b) {
                int pa = a[1] & 0xFF, pb = b[1] & 0xFF;
                if (pa == 0) pa = 255;
                if (pb == 0) pb = 255;
                return pa - pb;
            }
        });
        ByteArrayOutputStream bo = new ByteArrayOutputStream();
        for (byte[] v : sorted) bo.write(v, 4, v.length - 4); // [4..19] payload
        return bo.toByteArray();
    }

    // ---------- 工具 ----------
    int u16le(byte[] b, int o) { return (b[o] & 0xFF) | ((b[o + 1] & 0xFF) << 8); }
    int u16be(byte[] b, int o) { return ((b[o] & 0xFF) << 8) | (b[o + 1] & 0xFF); }
    long be32(byte[] v, int off) {
        if (v.length < off + 4) return 0;
        return ((long)(v[off] & 0xFF) << 24) | ((long)(v[off+1] & 0xFF) << 16)
                | ((long)(v[off+2] & 0xFF) << 8) | (long)(v[off+3] & 0xFF);
    }
    int optInt(JSONObject o, String k, int def) {
        try { return o.has(k) ? o.getInt(k) : def; } catch (Exception e) { return def; }
    }
    void putSafe(String key, Object val) { try { lastParsed.put(key, val); } catch (Exception ignored) {} }
    void putRaw(String key, String val) { try { rawSingle.put(key, val); } catch (Exception ignored) {} }

    String hex(byte[] b) {
        if (b == null) return "";
        StringBuilder sb = new StringBuilder();
        for (byte x : b) sb.append(String.format("%02X ", x & 0xFF));
        return sb.toString().trim();
    }
    JSONArray hexArray(List<byte[]> list) {
        JSONArray a = new JSONArray();
        for (byte[] b : list) a.put(hex(b));
        return a;
    }
    String joinRaw() {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < notifyPackets.size(); i++) {
            if (i > 0) sb.append("|");
            sb.append(notifyPackets.get(i));
        }
        return sb.toString();
    }

    void writeJsonFile(String json, File f) {
        try {
            f.getParentFile().mkdirs();
            FileOutputStream fos = new FileOutputStream(f, false);
            fos.write(json.getBytes("UTF-8"));
            fos.close();
        } catch (IOException e) {
            log("❌ 写 JSON 失败：" + e.getMessage());
        }
    }

    // ---------- 分享 JSON（把采集结果传到微信/文件管理器，供对表与上传）----------
    void shareJson() {
        if (lastJsonFilePath.isEmpty() || !new File(lastJsonFilePath).exists()) {
            toast("请先读一次全缓存");
            return;
        }
        try {
            File f = new File(lastJsonFilePath);
            Uri uri = FileProvider.getUriForFile(this, getPackageName() + ".fileprovider", f);
            Intent intent = new Intent(Intent.ACTION_SEND);
            intent.setType("application/json");
            intent.putExtra(Intent.EXTRA_STREAM, uri);
            intent.putExtra(Intent.EXTRA_SUBJECT, "BandSync 全缓存 " + deviceName);
            intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
            startActivity(Intent.createChooser(intent, "分享采集 JSON"));
        } catch (Exception e) {
            log("❌ 分享失败：" + e.getMessage());
            toast("分享失败，看日志");
        }
    }

    // ---------- 上传（ZeroTier 内网，可选；两用途分流是下一步）----------
    void uploadLast() {
        if (lastPayload == null) { toast("请先点「读全缓存」"); return; }
        String server = edtServer.getText().toString().trim();
        if (server.isEmpty()) { toast("请填服务端地址"); return; }
        final String url = server.replaceAll("/+$", "") + "/api/upload";
        final String body = lastPayload.toString();
        log("▲ 上传中：" + url);
        netExecutor.execute(() -> uploadInBackground(url, body));
    }

    void uploadInBackground(String url, String body) {
        HttpURLConnection conn = null;
        try {
            conn = (HttpURLConnection) new URL(url).openConnection();
            conn.setRequestMethod("POST");
            conn.setRequestProperty("Content-Type", "application/json; charset=utf-8");
            conn.setConnectTimeout(8000);
            conn.setReadTimeout(8000);
            conn.setDoOutput(true);
            OutputStream os = conn.getOutputStream();
            os.write(body.getBytes(StandardCharsets.UTF_8));
            os.flush();
            os.close();
            int code = conn.getResponseCode();
            String resp = readAll(code >= 400 ? conn.getErrorStream() : conn.getInputStream());
            final String result = "上传返回 HTTP " + code + "：" + resp;
            runOnUiThread(() -> { log(result); toast(code == 200 ? "✅ 上传成功" : "❌ 上传失败 " + code); });
        } catch (Exception e) {
            final String msg = "❌ 上传异常：" + e.getMessage();
            runOnUiThread(() -> { log(msg); toast("上传异常，检查地址/网络/ZeroTier"); });
        } finally {
            if (conn != null) conn.disconnect();
        }
    }

    String readAll(java.io.InputStream in) {
        if (in == null) return "(empty)";
        try {
            ByteArrayOutputStream bo = new ByteArrayOutputStream();
            byte[] buf = new byte[1024];
            int n;
            while ((n = in.read(buf)) > 0) bo.write(buf, 0, n);
            in.close();
            String s = bo.toString("UTF-8");
            return s.length() > 200 ? s.substring(0, 200) : s;
        } catch (Exception e) { return "(read err " + e.getMessage() + ")"; }
    }

    File csvPath() {
        File dir = getExternalFilesDir(null);
        if (dir == null) dir = getFilesDir();
        return new File(dir, "bandsync_cache.json");
    }
    File jsonPath() {
        File dir = getExternalFilesDir(null);
        if (dir == null) dir = getFilesDir();
        String ts = new SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(new Date());
        return new File(dir, "bandsync_cache_" + ts + ".json");
    }

    // ---------- UI ----------
    void log(String s) {
        logBuf.append(s).append("\n");
        if (logBuf.length() > 20000) logBuf.delete(0, logBuf.length() - 20000);
        runOnUiThread(() -> txtLog.setText(logBuf.toString()));
    }
    void updateDeviceList(String s) { runOnUiThread(() -> txtDevices.setText(s)); }
    void toast(String s) { runOnUiThread(() -> Toast.makeText(this, s, Toast.LENGTH_SHORT).show()); }
}
