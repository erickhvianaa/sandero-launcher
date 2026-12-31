package br.com.sandero.diagnostico;

import android.app.Activity;
import android.app.AlertDialog;
import android.bluetooth.*;
import android.content.*;
import android.content.pm.*;
import android.location.LocationManager;
import android.net.wifi.*;
import android.os.*;
import android.provider.Settings;
import android.text.InputType;
import android.view.View;
import android.widget.*;

import java.io.*;
import java.text.SimpleDateFormat;
import java.util.*;

/** Descobre o que a multimídia permite em Wi-Fi e Bluetooth e abre telas escondidas. */
public class MainActivity extends Activity {
    private static final UUID SPP = UUID.fromString("00001101-0000-1000-8000-00805F9B34FB");
    private final Handler ui = new Handler(Looper.getMainLooper());
    private final StringBuilder report = new StringBuilder();
    private LinearLayout content;
    private TextView logView;
    private BluetoothGatt gatt;
    private final Set<String> seenBonds = new HashSet<>();
    private BluetoothAdapter bt;
    private WifiManager wifi;
    private final Set<String> seen = new HashSet<>();
    private LinearLayout btList;
    private boolean onWifi;
    private BluetoothAdapter.LeScanCallback leScan;

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        bt = BluetoothAdapter.getDefaultAdapter();
        wifi = (WifiManager) getApplicationContext().getSystemService(WIFI_SERVICE);

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.HORIZONTAL);
        root.setPadding(12, 12, 12, 12);
        LinearLayout menu = column();
        menu.addView(button("Aparelho", this::device));
        menu.addView(button("Ajustes ocultos", this::shortcuts));
        menu.addView(button("Wi-Fi", this::wifiScreen));
        menu.addView(button("Bluetooth / LED / OBD", this::btScreen));
        menu.addView(button("Descobrir LED do painel", this::v2Start));
        menu.addView(button("Setas, alerta e portas", this::carBody));
        menu.addView(button("Salvar relatório", this::save));
        root.addView(scroll(menu), new LinearLayout.LayoutParams(0, -1, 1f));
        content = column();
        root.addView(scroll(content), new LinearLayout.LayoutParams(0, -1, 2.2f));
        logView = new TextView(this);
        logView.setTextSize(13);
        logView.setTextIsSelectable(true);
        logView.setPadding(12, 0, 0, 0);
        root.addView(scroll(logView), new LinearLayout.LayoutParams(0, -1, 2f));
        setContentView(root);

        IntentFilter f = new IntentFilter(BluetoothDevice.ACTION_FOUND);
        f.addAction(BluetoothAdapter.ACTION_DISCOVERY_FINISHED);
        f.addAction(BluetoothDevice.ACTION_BOND_STATE_CHANGED);
        f.addAction(WifiManager.SCAN_RESULTS_AVAILABLE_ACTION);
        registerReceiver(receiver, f);

        if (Build.VERSION.SDK_INT >= 23) {
            requestPermissions(new String[]{"android.permission.ACCESS_FINE_LOCATION",
                    "android.permission.WRITE_EXTERNAL_STORAGE"}, 1);
        }
        device();
    }

    @Override
    protected void onDestroy() {
        unregisterReceiver(receiver);
        if (body != null) body.stop();
        stopScan();
        closeGatt();
        super.onDestroy();
    }

    // ---------- tela ----------

    private LinearLayout column() {
        LinearLayout l = new LinearLayout(this);
        l.setOrientation(LinearLayout.VERTICAL);
        return l;
    }

    private ScrollView scroll(View v) {
        ScrollView s = new ScrollView(this);
        s.addView(v);
        return s;
    }

    private void leaveBody(String text) {
        if (body != null && (text.equals("Aparelho") || text.equals("Ajustes ocultos") || text.equals("Wi-Fi")
                || text.equals("Bluetooth / LED / OBD") || text.equals("Descobrir LED do painel"))) body.stop();
    }

    private Button button(String text, Runnable action) {
        Button b = new Button(this);
        b.setText(text);
        b.setAllCaps(false);
        b.setTextSize(16);
        b.setMinHeight(64);
        b.setOnClickListener(v -> {
            try {
                leaveBody(text);
                action.run();
            } catch (Throwable e) {
                log("Erro: " + e);
            }
        });
        return b;
    }

    private void log(String s) {
        ui.post(() -> {
            report.append(s).append('\n');
            logView.setText(report);
            if (logView.getParent() instanceof ScrollView) {
                ScrollView sc = (ScrollView) logView.getParent();
                sc.post(() -> sc.scrollTo(0, logView.getBottom()));
            }
        });
    }

    // ---------- carroceria ----------

    private Carroceria body;

    private void carBody() {
        onWifi = false;
        panelRun++;
        stopScan();
        if (nextTry != null) ui.removeCallbacks(nextTry);
        closeGatt();
        btList = null;
        if (body == null) body = new Carroceria(this, content, this::log);
        body.start();
    }

    // ---------- aparelho ----------

    private void device() {
        onWifi = false;
        content.removeAllViews();
        log("\n== APARELHO ==");
        log("Fabricante: " + Build.MANUFACTURER + " | Modelo: " + Build.MODEL);
        log("Device/placa: " + Build.DEVICE + " / " + Build.BOARD + " / " + Build.HARDWARE);
        log("Chip: " + prop("ro.board.platform"));
        log("Android " + Build.VERSION.RELEASE + " (API " + Build.VERSION.SDK_INT + ")");
        log("Firmware: " + Build.DISPLAY);
        PackageManager pm = getPackageManager();
        log("Wi-Fi: " + yes(pm.hasSystemFeature(PackageManager.FEATURE_WIFI)));
        log("Bluetooth no Android: " + yes(pm.hasSystemFeature(PackageManager.FEATURE_BLUETOOTH) && bt != null));
        log("Bluetooth LE (usado pelos LEDs): " + yes(pm.hasSystemFeature(PackageManager.FEATURE_BLUETOOTH_LE)));
        log("Localização ligada: " + yes(locationOn()));
        TextView t = new TextView(this);
        t.setTextSize(17);
        t.setText("1. Toque em Wi-Fi e procure as redes.\n\n2. Ligue os LEDs e o OBD (chave ligada), "
                + "feche o app de LED no celular e toque em Bluetooth.\n\n3. No fim, salve o relatório "
                + "e mande para o Claude (ou tire foto do texto à direita).");
        content.addView(t);
    }

    private String yes(boolean b) {
        return b ? "sim" : "NÃO";
    }

    private String prop(String key) {
        try (BufferedReader r = new BufferedReader(new InputStreamReader(
                Runtime.getRuntime().exec(new String[]{"getprop", key}).getInputStream()))) {
            return String.valueOf(r.readLine());
        } catch (Exception e) {
            return "?";
        }
    }

    private boolean locationOn() {
        LocationManager m = (LocationManager) getSystemService(LOCATION_SERVICE);
        try {
            return m.isProviderEnabled(LocationManager.GPS_PROVIDER)
                    || m.isProviderEnabled(LocationManager.NETWORK_PROVIDER);
        } catch (Exception e) {
            return false;
        }
    }

    private void open(Intent i) {
        try {
            startActivity(i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
        } catch (Exception e) {
            log("Essa multimídia não deixa abrir: " + e.getClass().getSimpleName());
            Toast.makeText(this, "Não disponível nesta multimídia", Toast.LENGTH_LONG).show();
        }
    }

    // ---------- atalhos ----------

    private void shortcuts() {
        onWifi = false;
        content.removeAllViews();
        String[][] list = {
                {"Ajustes do Android", Settings.ACTION_SETTINGS},
                {"Wi-Fi", Settings.ACTION_WIFI_SETTINGS},
                {"Wi-Fi: IP e avançado", Settings.ACTION_WIFI_IP_SETTINGS},
                {"Redes sem fio", Settings.ACTION_WIRELESS_SETTINGS},
                {"Bluetooth", Settings.ACTION_BLUETOOTH_SETTINGS},
                {"Localização (ligar para os LEDs)", Settings.ACTION_LOCATION_SOURCE_SETTINGS},
                {"Aplicativos e permissões", Settings.ACTION_APPLICATION_SETTINGS},
                {"Sobre o aparelho", Settings.ACTION_DEVICE_INFO_SETTINGS},
                {"Opções do desenvolvedor", Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS},
        };
        for (String[] s : list) content.addView(button(s[0], () -> open(new Intent(s[1]))));
        content.addView(button("Procurar telas escondidas", this::hidden));
    }

    private void hidden() {
        onWifi = false;
        content.removeAllViews();
        TextView warn = new TextView(this);
        warn.setText("Telas do fabricante. Só olhe: não mude nada em menus de fábrica ou MCU.");
        content.addView(warn);
        log("\n== TELAS ENCONTRADAS ==");
        String[] keys = {"setting", "wifi", "wlan", "bluetooth", ".bt", "factory", "engineer", "carinfo", "mcu"};
        PackageManager pm = getPackageManager();
        int n = 0;
        for (PackageInfo p : pm.getInstalledPackages(0)) {
            ActivityInfo[] acts;
            try {
                acts = pm.getPackageInfo(p.packageName, PackageManager.GET_ACTIVITIES).activities;
            } catch (Exception e) {
                continue;
            }
            if (acts == null || (p.applicationInfo.flags & ApplicationInfo.FLAG_SYSTEM) == 0) continue;
            for (ActivityInfo a : acts) {
                if (!a.exported || !a.enabled || a.permission != null) continue;
                String name = a.name.toLowerCase(Locale.US);
                for (String k : keys) {
                    if (name.contains(k)) {
                        String shortName = a.name.substring(a.name.lastIndexOf('.') + 1);
                        content.addView(button(shortName + "\n" + p.packageName,
                                () -> open(new Intent().setClassName(a.packageName, a.name))));
                        log(p.packageName + " / " + a.name);
                        n++;
                        break;
                    }
                }
            }
        }
        log(n + " telas");
    }

    // ---------- Wi-Fi ----------

    private void wifiScreen() {
        onWifi = true;
        btList = null;
        content.removeAllViews();
        content.addView(button("Procurar redes", this::wifiScan));
        content.addView(button("Abrir Wi-Fi do Android", () -> open(new Intent(Settings.ACTION_WIFI_SETTINGS))));
        content.addView(button("Ligar localização", () -> open(new Intent(Settings.ACTION_LOCATION_SOURCE_SETTINGS))));
        wifiScan();
    }

    private void wifiScan() {
        if (wifi == null) {
            log("Sem Wi-Fi no Android");
            return;
        }
        if (!wifi.isWifiEnabled()) log("Ligando Wi-Fi: " + yes(wifi.setWifiEnabled(true)));
        if (!locationOn()) log("ATENÇÃO: ligue a localização, senão a lista vem vazia.");
        log("\n== WI-FI ==");
        if (Build.VERSION.SDK_INT >= 21) log("Aceita 5 GHz: " + yes(wifi.is5GHzBandSupported()));
        log("Procurando redes...");
        log("Pedido de busca aceito: " + yes(wifi.startScan()));
        log("Aguarde 8 segundos...");
        ui.removeCallbacks(wifiTask);
        ui.postDelayed(wifiTask, 8000);
    }

    private final Runnable wifiTask = () -> {
        if (onWifi) {
            try {
                wifiResults();
            } catch (Throwable e) {
                log("Erro ao ler redes: " + e);
            }
        }
    };

    private void wifiResults() {
        List<ScanResult> list = wifi.getScanResults();
        int n24 = 0, n5 = 0;
        content.removeAllViews();
        content.addView(button("Procurar de novo", this::wifiScan));
        for (ScanResult r : list) {
            boolean five = r.frequency > 4000;
            if (five) n5++;
            else n24++;
            String label = (r.SSID.length() == 0 ? "(oculta)" : r.SSID) + "  •  "
                    + (five ? "5 GHz" : "2,4 GHz") + "  •  " + r.level + " dBm";
            log(label + " (" + r.frequency + " MHz)");
            content.addView(button(label, () -> askPassword(r)));
        }
        log("Total: " + n24 + " em 2,4 GHz e " + n5 + " em 5 GHz");
    }

    private void askPassword(ScanResult r) {
        EditText e = new EditText(this);
        e.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD);
        e.setHint("Senha (vazio se for rede aberta)");
        new AlertDialog.Builder(this).setTitle(r.SSID).setView(e)
                .setPositiveButton("Conectar", (d, w) -> connectWifi(r.SSID, e.getText().toString()))
                .setNegativeButton("Cancelar", null).show();
    }

    private void connectWifi(String ssid, String pass) {
        WifiConfiguration c = new WifiConfiguration();
        c.SSID = "\"" + ssid + "\"";
        if (pass.length() == 0) c.allowedKeyManagement.set(WifiConfiguration.KeyMgmt.NONE);
        else c.preSharedKey = "\"" + pass + "\"";
        int id = wifi.addNetwork(c);
        if (id < 0) {
            log("O Android recusou salvar a rede (se ela já existe, conecte pela tela de Wi-Fi).");
            return;
        }
        wifi.disconnect();
        log("Conectando em " + ssid + ": " + yes(wifi.enableNetwork(id, true)));
        wifi.reconnect();
        ui.postDelayed(() -> log("Situação: " + wifi.getConnectionInfo().getSupplicantState()
                + " " + wifi.getConnectionInfo().getSSID()), 8000);
    }

    // ---------- Bluetooth ----------

    private void btScreen() {
        panelRun++;
        onWifi = false;
        if (nextTry != null) ui.removeCallbacks(nextTry);
        closeGatt();
        content.removeAllViews();
        content.addView(button("Procurar aparelhos", this::btScan));
        content.addView(button("Abrir Bluetooth do Android", () -> open(new Intent(Settings.ACTION_BLUETOOTH_SETTINGS))));
        content.addView(button("Ligar localização", () -> open(new Intent(Settings.ACTION_LOCATION_SOURCE_SETTINGS))));
        btList = column();
        content.addView(btList);
        btScan();
    }

    private void btScan() {
        log("\n== BLUETOOTH ==");
        if (bt == null) {
            log("O Android desta multimídia NÃO tem Bluetooth. O que conecta o celular é um módulo separado.");
            return;
        }
        if (!bt.isEnabled()) {
            log("Bluetooth do Android desligado. Pedido para ligar: " + yes(bt.enable()));
            log("Se disse sim, espere uns segundos e toque em Procurar. Se não ligar, anote isso.");
            return;
        }
        log("Nome: " + bt.getName() + " | endereço: " + bt.getAddress());
        stopScan();
        seen.clear();
        btList.removeAllViews();
        for (BluetoothDevice d : bt.getBondedDevices()) add(d, "pareado");
        if (!locationOn()) log("ATENÇÃO: ligue a localização. Sem ela os LEDs não aparecem.");
        bt.cancelDiscovery();
        startLe();
    }

    private final Runnable startLeTask = this::startLe;
    private final Runnable endLeTask = () -> {
        stopScan();
        log("Busca de LEDs terminada. Procurando os outros aparelhos...");
        log("Busca comum: " + yes(bt.startDiscovery()));
    };

    private void startLe() {
        if (bt == null || !bt.isEnabled()) return;
        leScan = (d, rssi, data) -> ui.post(() -> add(d, "LE " + rssi + " dBm"));
        log("Busca de LEDs (12 segundos, aguarde): " + yes(bt.startLeScan(leScan)));
        ui.postDelayed(endLeTask, 12000);
    }

    private void stopScan() {
        ui.removeCallbacks(startLeTask);
        ui.removeCallbacks(endLeTask);
        try {
            if (bt != null && leScan != null) bt.stopLeScan(leScan);
        } catch (Exception ignored) {
        }
        leScan = null;
    }

    private void add(BluetoothDevice d, String how) {
        if (btList == null || !seen.add(d.getAddress())) return;
        int type = d.getType();
        String kind = type == 1 ? "clássico" : type == 2 ? "LE" : type == 3 ? "duplo" : "?";
        String label = (d.getName() == null ? "(sem nome)" : d.getName()) + "\n" + d.getAddress() + " • " + kind + " • " + how;
        log(label.replace('\n', ' '));
        btList.addView(button(label, () -> new AlertDialog.Builder(this).setTitle(label)
                .setItems(new String[]{"Testar como LED", "Testar como OBD", "Parear"}, (x, i) -> {
                    stopScan();
                    bt.cancelDiscovery();
                    if (i == 0) led(d);
                    else if (i == 1) obd(d);
                    else log("Pedido de pareamento: " + yes(d.createBond()) + " (PIN comum: 1234 ou 0000)");
                }).show()));
    }

    private void obd(BluetoothDevice d) {
        log("\n== TESTE OBD: " + d.getName() + " ==");
        new Thread(() -> {
            String[] ways = {"normal", "sem criptografia", "canal 1"};
            for (int w = 0; w < ways.length; w++) {
                BluetoothSocket s = null;
                try {
                    log("Tentativa " + ways[w] + "...");
                    if (w == 0) s = d.createRfcommSocketToServiceRecord(SPP);
                    else if (w == 1) s = d.createInsecureRfcommSocketToServiceRecord(SPP);
                    else s = (BluetoothSocket) d.getClass().getMethod("createRfcommSocket", int.class).invoke(d, 1);
                    s.connect();
                    log("Conectou. Enviando ATZ...");
                    s.getOutputStream().write("ATZ\r".getBytes("US-ASCII"));
                    StringBuilder sb = new StringBuilder();
                    long end = System.currentTimeMillis() + 4000;
                    while (System.currentTimeMillis() < end) {
                        if (s.getInputStream().available() > 0) {
                            int c = s.getInputStream().read();
                            if (c == '>') break;
                            sb.append((char) c);
                        } else Thread.sleep(20);
                    }
                    log("Resposta: " + (sb.length() == 0 ? "nenhuma" : sb.toString().trim()));
                    return;
                } catch (Throwable e) {
                    log("Falhou: " + e.getMessage());
                } finally {
                    try {
                        if (s != null) s.close();
                        Thread.sleep(1500);
                    } catch (Exception ignored) {
                    }
                }
            }
            log("Nenhuma forma conectou ao OBD.");
        }).start();
    }

    private void closeGatt() {
        if (gatt != null) {
            gatt.disconnect();
            gatt.close();
            gatt = null;
        }
    }

    private int attempt;
    private static final String[] WAYS = {"rápido", "rápido com prioridade", "espera curta", "automático"};
    private Runnable nextTry;

    private void led(BluetoothDevice d) {
        attempt = 0;
        stopScan();
        if (nextTry != null) ui.removeCallbacks(nextTry);
        log("\n== TESTE LED: " + d.getName() + " ==");
        connectLed(d);
    }

    private void connectLed(BluetoothDevice d) {
        closeGatt();
        attempt++;
        log("Conectando (tentativa " + attempt + " de 12)...  modo " + WAYS[(attempt - 1) % 4]);
        final boolean[] ready = {false}, over = {false};
        final Runnable retry = () -> {
            if (over[0] || ready[0]) return;
            over[0] = true;
            closeGatt();
            if (attempt < 12) {
                Runnable again = () -> connectLed(d);
                nextTry = again;
                ui.postDelayed(again, 2500);
            }
            else log("Não consegui ler os canais deste LED.");
        };
        BluetoothGattCallback cb = new BluetoothGattCallback() {
            @Override
            public void onConnectionStateChange(BluetoothGatt g, int status, int state) {
                ui.post(() -> {
                    if (g != gatt) return;
                    boolean on = state == BluetoothProfile.STATE_CONNECTED;
                    log("Conexão: status " + status + ", " + (on ? "conectado" : "desconectado"));
                    int way = (attempt - 1) % 4;
                    if (on && way == 1) g.requestConnectionPriority(BluetoothGatt.CONNECTION_PRIORITY_HIGH);
                    if (on) ui.postDelayed(() -> {
                        if (g == gatt && !over[0]) log("Lendo canais: " + yes(g.discoverServices()));
                    }, way == 2 ? 250 : 0);
                    else if (!ready[0]) retry.run();
                });
            }

            @Override
            public void onServicesDiscovered(BluetoothGatt g, int status) {
                ui.post(() -> {
                    if (g != gatt || over[0]) return;
                    if (g.getServices().isEmpty()) {
                        log("Lista de canais vazia (status " + status + ")");
                        retry.run();
                        return;
                    }
                    ready[0] = true;
                    log("Funcionou no modo " + WAYS[(attempt - 1) % 4]);
                    for (BluetoothGattService sv : g.getServices()) {
                        log("Serviço " + sv.getUuid());
                        for (BluetoothGattCharacteristic c : sv.getCharacteristics())
                            log("   canal " + c.getUuid() + " (prop " + c.getProperties() + ")");
                    }
                    colors(g, String.valueOf(d.getName()).trim());
                });
            }

            @Override
            public void onCharacteristicWrite(BluetoothGatt g, BluetoothGattCharacteristic c, int status) {
                log("   gravado, status " + status);
            }
        };
        gatt = Build.VERSION.SDK_INT >= 23
                ? d.connectGatt(this, (attempt - 1) % 4 == 3, cb, BluetoothDevice.TRANSPORT_LE)
                : d.connectGatt(this, false, cb);
        ui.postDelayed(retry, 15000);
    }

    private BluetoothGattCharacteristic find(BluetoothGatt g, String shortId) {
        for (BluetoothGattService s : g.getServices())
            for (BluetoothGattCharacteristic c : s.getCharacteristics())
                if (c.getUuid().toString().startsWith("0000" + shortId)) return c;
        return null;
    }

    private static byte[] bytes(int... v) {
        byte[] b = new byte[v.length];
        for (int i = 0; i < v.length; i++) b[i] = (byte) v[i];
        return b;
    }

    private void send(BluetoothGatt g, BluetoothGattCharacteristic c, byte[] data, int delay) {
        ui.postDelayed(() -> {
            if (g != gatt) return;
            c.setWriteType((c.getProperties() & BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE) != 0
                    ? BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE
                    : BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT);
            c.setValue(data);
            if (!g.writeCharacteristic(c)) log("Envio recusado");
        }, delay);
    }

    /** LEDCAR usa o canal ffe1 e exige uma senha inicial; ELK usa o canal fff3. */
    private void colors(BluetoothGatt g, String name) {
        BluetoothGattCharacteristic car = find(g, "ffe1"), elk = find(g, "fff3");
        if (car == null && elk == null) {
            log("Protocolo não reconhecido. Mande o relatório com os canais acima.");
            return;
        }
        if (car != null && name.startsWith("LEDCAR")) {
            Calendar now = Calendar.getInstance();
            int day = now.get(Calendar.DAY_OF_WEEK);
            int week = day == Calendar.SUNDAY ? 7 : day - 1;
            send(g, car, bytes(0x2a, 0x02, 0xa1, 0x23, 0x45, 0x67,
                    (week << 5) | now.get(Calendar.HOUR_OF_DAY), now.get(Calendar.MINUTE), 0xaf), 300);
        }
        content.removeAllViews();
        btList = null;
        TextView t = new TextView(this);
        t.setText(name + "\nToque nas cores e olhe qual luz muda.");
        content.addView(t);
        String[] names = {"Vermelho", "Verde", "Azul", "Branco"};
        int[][] rgb = {{255, 0, 0}, {0, 255, 0}, {0, 0, 255}, {255, 255, 255}};
        for (int i = 0; i < names.length; i++) {
            final int[] v = rgb[i];
            final String n = names[i];
            content.addView(button(n, () -> {
                log("Cor: " + n);
                if (elk != null) {
                    send(g, elk, bytes(0x7e, 0x00, 0x04, 0xf0, 0x00, 0x01, 0xff, 0x00, 0xef), 0);
                    send(g, elk, bytes(0x7e, 0x00, 0x05, 0x03, v[0], v[1], v[2], 0x00, 0xef), 250);
                    send(g, elk, bytes(0x7e, 0x07, 0x05, 0x03, v[0], v[1], v[2], 0x10, 0xef), 500);
                } else {
                    send(g, car, bytes(0x7e, 0xff, 0x04, 0x01, 0x00, 0xff, 0xff, 0x00, 0xef), 0);
                    send(g, car, bytes(0x7e, 0xff, 0x05, 0x03, v[0], v[1], v[2], 0xff, 0xef), 250);
                    if (name.startsWith("LEDCAR-01")) {
                        send(g, car, bytes(0x7b, 0xff, 0x04, 0x01, 0xff, 0xff, 0xff, 0xff, 0xbf), 500);
                        send(g, car, bytes(0x7b, 0xff, 0x07, v[0], v[1], v[2], 0x00, 0xff, 0xbf), 750);
                    }
                }
            }));
        }
        content.addView(button("Desconectar", () -> {
            closeGatt();
            btScreen();
        }));
    }

    // ---------- LED do painel ----------

    private static final String CONSOLE = "C0:00:00:00:00:F1", PANEL = "C0:00:00:23:10:55";
    private static final String[] PANEL_WAYS = {"esperar 3 s e ler", "esperar 8 s e ler", "conexão automática"};
    private int panelRun, panelTry, handle, sweep, retried;
    private boolean refused;
    private BluetoothGattCharacteristic blind;

    private void panelStart() {
        onWifi = false;
        stopScan();
        if (nextTry != null) ui.removeCallbacks(nextTry);
        closeGatt();
        if (bt == null || !bt.isEnabled()) {
            log("Ligue o Bluetooth e toque de novo.");
            return;
        }
        bt.cancelDiscovery();
        final int run = ++panelRun;
        panelTry = 0;
        handle = -1;
        sweep = 2;
        retried = 0;
        blind = null;
        content.removeAllViews();
        btList = null;
        TextView t = new TextView(this);
        t.setTextSize(17);
        t.setText("Olhe o LED do PAINEL. O teste roda sozinho por alguns minutos e tenta deixar o painel VERDE.\n\n"
                + "Se ele mudar, toque no botão abaixo na hora.");
        content.addView(t);
        content.addView(button("O painel mudou! Parar", this::found));
        content.addView(button("Cancelar", () -> {
            panelRun++;
            closeGatt();
            log("Teste do painel cancelado");
        }));
        log("\n== LED DO PAINEL ==");
        log("Acordando o Bluetooth...");
        final BluetoothAdapter.LeScanCallback quick = (d, rssi, data) -> {
        };
        bt.startLeScan(quick);
        later(run, () -> {
            bt.stopLeScan(quick);
            learn(run, 1);
        }, 5000);
    }

    private void later(int run, Runnable r, int delay) {
        ui.postDelayed(() -> {
            if (run != panelRun) return;
            try {
                r.run();
            } catch (Throwable e) {
                log("Erro: " + e);
            }
        }, delay);
    }

    private BluetoothGatt open(String address, BluetoothGattCallback cb) {
        BluetoothDevice d = bt.getRemoteDevice(address);
        return Build.VERSION.SDK_INT >= 23
                ? d.connectGatt(this, false, cb, BluetoothDevice.TRANSPORT_LE)
                : d.connectGatt(this, false, cb);
    }

    /** Passo 1: lê no LED do console o endereço interno (handle) do canal de cores. */
    private void learn(int run, int n) {
        closeGatt();
        log("Lendo o LED do console como referência (" + n + "/8)...");
        final boolean[] done = {false};
        Runnable next = () -> {
            if (done[0]) return;
            done[0] = true;
            closeGatt();
            if (n < 8) later(run, () -> learn(run, n + 1), 2000);
            else {
                log("Não li o console; sigo sem a gravação direta.");
                later(run, () -> panelTry(run), 2000);
            }
        };
        gatt = open(CONSOLE, new BluetoothGattCallback() {
            @Override
            public void onConnectionStateChange(BluetoothGatt g, int status, int state) {
                later(run, () -> {
                    if (g != gatt) return;
                    if (state == BluetoothProfile.STATE_CONNECTED) g.discoverServices();
                    else next.run();
                }, 0);
            }

            @Override
            public void onServicesDiscovered(BluetoothGatt g, int status) {
                later(run, () -> {
                    if (g != gatt || done[0]) return;
                    BluetoothGattCharacteristic c = find(g, "ffe1");
                    if (c == null) return;
                    done[0] = true;
                    handle = c.getInstanceId();
                    log("Referência lida: canal " + handle);
                    closeGatt();
                    later(run, () -> panelTry(run), 2000);
                }, 0);
            }
        });
        later(run, next, 12000);
    }

    /** Passo 2: tenta o painel, alternando as três formas. */
    private void panelTry(int run) {
        closeGatt();
        if (panelTry >= 20) {
            log("Fim: 20 tentativas no painel. Salve o relatório.");
            return;
        }
        int way = panelTry % 3;
        panelTry++;
        log("Painel, tentativa " + panelTry + " de 20: " + PANEL_WAYS[way]);
        if (panelTry % 4 == 0) {
            bt.disable();
            later(run, () -> bt.enable(), 2500);
            later(run, () -> panelConnect(run, way), 8000);
        } else {
            panelConnect(run, way);
        }
    }

    private void panelConnect(int run, int way) {
        final boolean[] done = {false};
        Runnable next = () -> {
            if (done[0]) return;
            done[0] = true;
            closeGatt();
            later(run, () -> panelTry(run), 2000);
        };
        gatt = openPanel(way == 2, new BluetoothGattCallback() {
            @Override
            public void onConnectionStateChange(BluetoothGatt g, int status, int state) {
                later(run, () -> {
                    if (g != gatt) return;
                    boolean on = state == BluetoothProfile.STATE_CONNECTED;
                    log("   " + (on ? "conectado" : "desconectado") + ", status " + status);
                    if (!on) {
                        if (upAt > 0) log("   a ligação durou " + (android.os.SystemClock.elapsedRealtime() - upAt) + " ms");
                        upAt = 0;
                        next.run();
                    } else {
                        upAt = android.os.SystemClock.elapsedRealtime();
                        burst(g);
                    }
                }, 0);
            }

            @Override
            public void onServicesDiscovered(BluetoothGatt g, int status) {
                later(run, () -> {
                    if (g != gatt || done[0] || find(g, "ffe1") == null) return;
                    done[0] = true;
                    log("CANAIS DO PAINEL LIDOS, modo " + PANEL_WAYS[way]);
                    panelRun++;
                    blind = find(g, "ffe1");
                    int[] ch = {blind.getInstanceId()};
                    log("Canal de cores do painel: " + ch[0]);
                    paint(g, ch[0], 0, 255, 0);
                    confirm(g, ch);
                }, 0);
            }

            @Override
            public void onCharacteristicWrite(BluetoothGatt g, BluetoothGattCharacteristic c, int status) {
                log("   gravado, status " + status);
            }
        });
        final BluetoothGatt mine = gatt;
        later(run, () -> {
            BluetoothManager m = (BluetoothManager) getSystemService(BLUETOOTH_SERVICE);
            if (gatt == mine && m.getConnectionState(mine.getDevice(), BluetoothProfile.GATT) != BluetoothProfile.STATE_CONNECTED)
                next.run();
        }, way == 2 ? 25000 : 12000);
        later(run, () -> {
            if (gatt == mine) next.run();
        }, 45000);
    }

    private long upAt;

    /** Sem ler os canais: manda os comandos nos primeiros instantes da ligação, todos em verde. */
    private void burst(BluetoothGatt g) {
        // primeiras 10 tentativas no canal do console; depois os vizinhos
        int[] others = {2, 5, 6, 9, 11, 13, 14, 16, 18, 21};
        final int channel = panelTry <= 10 ? Math.max(handle, 3) : others[(panelTry - 11) % others.length];
        try {
            BluetoothGattService sv = new BluetoothGattService(
                    UUID.fromString("0000ffe0-0000-1000-8000-00805f9b34fb"), BluetoothGattService.SERVICE_TYPE_PRIMARY);
            final BluetoothGattCharacteristic c = new BluetoothGattCharacteristic(
                    UUID.fromString("0000ffe1-0000-1000-8000-00805f9b34fb"), 22, BluetoothGattCharacteristic.PERMISSION_WRITE);
            sv.addCharacteristic(c);
            setField(sv, "mDevice", g.getDevice());
            blind = c;
            java.util.Calendar now = java.util.Calendar.getInstance();
            int day = now.get(java.util.Calendar.DAY_OF_WEEK);
            int week = day == java.util.Calendar.SUNDAY ? 7 : day - 1;
            byte[] auth = bytes(0x2a, 0x02, 0xa1, 0x23, 0x45, 0x67, (week << 5) | now.get(java.util.Calendar.HOUR_OF_DAY), now.get(java.util.Calendar.MINUTE), 0xaf);
            byte[] color = bytes(0x7b, 0x01, 0x0e, 0xfd, 0, 255, 0, 0x01, 0xbf);
            final byte[][] frames = {auth, color,
                    bytes(0x7b, 0xff, 0x04, 0x01, 0xff, 0xff, 0xff, 0xff, 0xbf),
                    bytes(0x7b, 0xff, 0x01, 0x20, 0x64, 0x00, 0xff, 0xff, 0xbf),
                    color, color};
            final int[] sent = {0};
            log("   enviando no canal " + channel);
            for (int i = 0; i < frames.length; i++) {
                final int n = i;
                ui.postDelayed(() -> {
                    if (g != gatt) return;
                    try {
                        setField(c, "mInstance", channel);
                        setField(g, "mDeviceBusy", Boolean.FALSE);
                        c.setWriteType(BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE);
                        c.setValue(frames[n]);
                        if (g.writeCharacteristic(c)) sent[0]++;
                    } catch (Exception e) {
                        log("   erro: " + e);
                    }
                    if (n == frames.length - 1) log("   " + sent[0] + " de " + frames.length + " comandos aceitos");
                }, i * 40);
            }
        } catch (Exception e) {
            log("   gravação direta indisponível: " + e);
        }
    }

    // ---- 2.2: grava sem ler os canais; primeiro prova no console, depois varre o painel numa ligação só ----
    private int ch, drops, run2;
    private boolean onConsole;
    private BluetoothGattCharacteristic raw;

    private void v2Start() {
        stopScan();
        if (nextTry != null) ui.removeCallbacks(nextTry);
        closeGatt();
        if (bt == null || !bt.isEnabled()) {
            log("Ligue o Bluetooth e toque de novo.");
            return;
        }
        bt.cancelDiscovery();
        run2 = ++panelRun;
        log("\n== 2.2: PASSO 1, console sem ler canais ==");
        onConsole = true;
        ch = 3;
        drops = 0;
        content.removeAllViews();
        btList = null;
        content.addView(v2Text("Olhe o LED do CONSOLE. Em alguns segundos ele deve ficar VERDE."));
        content.addView(button("Console ficou VERDE → testar o painel", this::v2Panel));
        content.addView(button("Console NÃO mudou (tentar de novo)", () -> {
            log("Console não mudou.");
            v2Start();
        }));
        v2Connect(run2);
    }

    private TextView v2Text(String s) {
        TextView t = new TextView(this);
        t.setTextSize(20);
        t.setText(s);
        return t;
    }

    private void v2Panel() {
        closeGatt();
        run2 = ++panelRun;
        log("Console ficou verde: o envio direto funciona.\n== PASSO 2, painel, canais 1 a 80 ==");
        onConsole = false;
        ch = 1;
        drops = 0;
        content.removeAllViews();
        TextView t = v2Text("Olhe o LED do PAINEL. Quando ele mudar, toque no botão na hora.");
        content.addView(t);
        content.addView(button("O PAINEL MUDOU", this::v2Found));
        ui.postDelayed(() -> v2Connect(run2), 2000);
    }

    private void v2Connect(int run) {
        if (run != panelRun) return;
        closeGatt();
        BluetoothDevice d = bt.getRemoteDevice(onConsole ? CONSOLE : PANEL);
        BluetoothGattCallback cb = new BluetoothGattCallback() {
            @Override
            public void onConnectionStateChange(BluetoothGatt g, int status, int state) {
                ui.post(() -> {
                    if (g != gatt || run != panelRun) return;
                    if (state == BluetoothProfile.STATE_CONNECTED) {
                        log("   conectado");
                        if (v2Prepare(g)) v2Tick(run, g);
                    } else {
                        log("   caiu no canal " + ch + " (status " + status + ")");
                        v2Retry(run);
                    }
                });
            }
        };
        gatt = Build.VERSION.SDK_INT >= 23 ? d.connectGatt(this, false, cb, BluetoothDevice.TRANSPORT_LE)
                : d.connectGatt(this, false, cb);
    }

    private void v2Retry(int run) {
        closeGatt();
        if (++drops > 60) {
            log("Muitas quedas; parei no canal " + ch + ". Salve o relatório.");
            return;
        }
        if (!onConsole && ch > 1) ch--;
        ui.postDelayed(() -> v2Connect(run), 1500);
    }

    private boolean v2Prepare(BluetoothGatt g) {
        try {
            BluetoothGattService sv = new BluetoothGattService(
                    UUID.fromString("0000ffe0-0000-1000-8000-00805f9b34fb"), BluetoothGattService.SERVICE_TYPE_PRIMARY);
            raw = new BluetoothGattCharacteristic(
                    UUID.fromString("0000ffe1-0000-1000-8000-00805f9b34fb"), 22, BluetoothGattCharacteristic.PERMISSION_WRITE);
            sv.addCharacteristic(raw);
            setField(sv, "mDevice", g.getDevice());
            return true;
        } catch (Exception e) {
            log("Gravação direta indisponível: " + e);
            return false;
        }
    }

    private boolean v2Write(BluetoothGatt g, byte[] data) {
        if (g != gatt) return false;
        try {
            setField(raw, "mInstance", ch);
            setField(g, "mDeviceBusy", Boolean.FALSE);
            raw.setWriteType(BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE);
            raw.setValue(data);
            return g.writeCharacteristic(raw);
        } catch (Exception e) {
            log("   erro: " + e);
            return false;
        }
    }

    private void v2Color(BluetoothGatt g, int r, int gr, int b) {
        java.util.Calendar now = java.util.Calendar.getInstance();
        int day = now.get(java.util.Calendar.DAY_OF_WEEK);
        int week = day == java.util.Calendar.SUNDAY ? 7 : day - 1;
        byte[][] f = {
                bytes(0x2a, 0x02, 0xa1, 0x23, 0x45, 0x67, (week << 5) | now.get(java.util.Calendar.HOUR_OF_DAY), now.get(java.util.Calendar.MINUTE), 0xaf),
                onConsole ? bytes(0x7e, 0xff, 0x04, 0x01, 0x00, 0xff, 0xff, 0x00, 0xef)
                        : bytes(0x7b, 0xff, 0x04, 0x01, 0xff, 0xff, 0xff, 0xff, 0xbf),
                onConsole ? bytes(0x7e, 0xff, 0x01, 100, 0x00, 0xff, 0xff, 0xff, 0xef)
                        : bytes(0x7b, 0xff, 0x01, 0x20, 0x64, 0x00, 0xff, 0xff, 0xbf),
                onConsole ? bytes(0x7e, 0xff, 0x05, 0x03, r, gr, b, 0xff, 0xef)
                        : bytes(0x7b, 0x01, 0x0e, 0xfd, r, gr, b, 0x01, 0xbf)};
        for (int i = 0; i < f.length; i++) {
            final byte[] data = f[i];
            ui.postDelayed(() -> v2Write(g, data), i * 120);
        }
    }

    private void v2Tick(int run, BluetoothGatt g) {
        if (run != panelRun || g != gatt) return;
        if (!onConsole && ch > 80) {
            log("Canais 1 a 80 testados sem o toque em MUDOU. Salve o relatório.");
            closeGatt();
            return;
        }
        log("   canal " + ch);
        v2Color(g, 0, 255, 0);
        ui.postDelayed(() -> {
            if (run != panelRun || g != gatt) return;
            if (!onConsole) ch++;
            v2Tick(run, g);
        }, onConsole ? 3000 : 700);
    }

    private void v2Found() {
        panelRun++; // para a varredura sem soltar a ligação
        log("PAINEL MUDOU perto do canal " + ch + " (quedas: " + drops + ")");
        content.removeAllViews();
        TextView t = v2Text("Canal " + ch + ". Teste as cores; se não mudar, volte um canal.");
        content.addView(t);
        String[] names = {"Vermelho", "Verde", "Azul"};
        int[][] rgb = {{255, 0, 0}, {0, 255, 0}, {0, 0, 255}};
        for (int i = 0; i < 3; i++) {
            final int k = i;
            content.addView(button(names[i], () -> {
                if (gatt == null) return;
                log("cor " + names[k] + " no canal " + ch);
                v2Color(gatt, rgb[k][0], rgb[k][1], rgb[k][2]);
            }));
        }
        content.addView(button("Canal anterior", () -> {
            if (ch > 1) ch--;
            t.setText("Canal " + ch);
        }));
    }

    private BluetoothGatt openPanel(boolean auto, BluetoothGattCallback cb) {
        BluetoothDevice d = bt.getRemoteDevice(PANEL);
        return Build.VERSION.SDK_INT >= 23
                ? d.connectGatt(this, auto, cb, BluetoothDevice.TRANSPORT_LE)
                : d.connectGatt(this, auto, cb);
    }

    private static void setField(Object o, String name, Object value) throws Exception {
        java.lang.reflect.Field f = o.getClass().getDeclaredField(name);
        f.setAccessible(true);
        f.set(o, value);
    }

    /** Grava sem esperar a leitura dos canais, testando um endereço interno de cada vez. */
    private void direct(int run, BluetoothGatt g) {
        try {
            BluetoothGattService sv = new BluetoothGattService(
                    UUID.fromString("0000ffe0-0000-1000-8000-00805f9b34fb"), BluetoothGattService.SERVICE_TYPE_PRIMARY);
            blind = new BluetoothGattCharacteristic(
                    UUID.fromString("0000ffe1-0000-1000-8000-00805f9b34fb"), 22, BluetoothGattCharacteristic.PERMISSION_WRITE);
            sv.addCharacteristic(blind);
            setField(sv, "mDevice", g.getDevice());
            step(run, g);
        } catch (Exception e) {
            log("   gravação direta indisponível: " + e);
        }
    }

    private void step(int run, BluetoothGatt g) {
        if (g != gatt) return;
        if (sweep > 30) {
            log("Todos os canais testados.");
            panelRun++;
            closeGatt();
            return;
        }
        log("   canal " + sweep);
        refused = false;
        paint(g, sweep, 0, 255, 0);
        later(run, () -> {
            if (g != gatt) return;
            if (refused && retried != sweep) {
                retried = sweep;
                log("   recusou; reconectando para repetir o canal " + sweep);
                closeGatt();
                later(run, () -> panelTry(run), 2000);
                return;
            }
            sweep++;
            step(run, g);
        }, 800);
    }

    /** Senha, ligar e cor, nos dois formatos do LEDCAR-01. */
    private void paint(BluetoothGatt g, int channel, int r, int gr, int b) {
        Calendar now = Calendar.getInstance();
        int day = now.get(Calendar.DAY_OF_WEEK);
        int week = day == Calendar.SUNDAY ? 7 : day - 1;
        byte[][] frames = {
                bytes(0x2a, 0x02, 0xa1, 0x23, 0x45, 0x67, (week << 5) | now.get(Calendar.HOUR_OF_DAY), now.get(Calendar.MINUTE), 0xaf),
                // comandos confirmados pelo iPhone no painel: ligar, brilho 100% e cor em lista de uma cor
                bytes(0x7b, 0xff, 0x04, 0x01, 0xff, 0xff, 0xff, 0xff, 0xbf),
                bytes(0x7b, 0xff, 0x01, 0x20, 0x64, 0x00, 0xff, 0xff, 0xbf),
                bytes(0x7b, 0x01, 0x0e, 0xfd, r, gr, b, 0x01, 0xbf)};
        BluetoothGattCharacteristic c = blind;
        for (int i = 0; i < frames.length; i++) {
            final byte[] data = frames[i];
            ui.postDelayed(() -> {
                if (g != gatt) return;
                try {
                    setField(c, "mInstance", channel);
                    setField(g, "mDeviceBusy", Boolean.FALSE);
                } catch (Exception ignored) {
                }
                c.setWriteType(BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE);
                c.setValue(data);
                if (!g.writeCharacteristic(c)) refused = true;
            }, i * 130);
        }
    }

    /** Para a varredura sem desconectar, para confirmar qual canal funcionou. */
    private void found() {
        panelRun++;
        log("PAINEL MUDOU perto do canal " + sweep + ", tentativa " + panelTry);
        if (gatt == null || blind == null) return;
        confirm(gatt, new int[]{Math.min(sweep, 30)});
    }

    private void confirm(BluetoothGatt g, int[] ch) {
        content.removeAllViews();
        TextView t = new TextView(this);
        t.setTextSize(18);
        t.setText("Canal " + ch[0] + "\nToque nas cores. Se o painel não mudar, tente o canal anterior.");
        content.addView(t);
        String[] names = {"Vermelho", "Verde", "Azul"};
        int[][] rgb = {{255, 0, 0}, {0, 255, 0}, {0, 0, 255}};
        for (int i = 0; i < 3; i++) {
            final int[] v = rgb[i];
            final String n = names[i];
            content.addView(button(n, () -> {
                log("Painel " + n + " no canal " + ch[0]);
                paint(g, ch[0], v[0], v[1], v[2]);
            }));
        }
        content.addView(button("Canal anterior", () -> {
            ch[0] = Math.max(1, ch[0] - 1);
            confirm(g, ch);
        }));
        content.addView(button("Próximo canal", () -> {
            ch[0]++;
            confirm(g, ch);
        }));
    }

    private final BroadcastReceiver receiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context c, Intent i) {
            try {
                String a = String.valueOf(i.getAction());
                BluetoothDevice d = i.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE);
                if (a.equals(BluetoothDevice.ACTION_FOUND)) add(d, "encontrado");
                else if (a.equals(BluetoothAdapter.ACTION_DISCOVERY_FINISHED)) log("Busca terminada: " + seen.size() + " aparelhos");
                else if (a.equals(BluetoothDevice.ACTION_BOND_STATE_CHANGED))
                    if (seenBonds.add(d.getAddress() + d.getBondState())) log("Pareamento " + d.getName() + ": " + (d.getBondState() == 12 ? "feito" : d.getBondState() == 11 ? "em andamento" : "não pareado"));
                else if (a.equals(WifiManager.SCAN_RESULTS_AVAILABLE_ACTION) && onWifi)
                    wifiResults();
            } catch (Throwable e) {
                log("Erro: " + e);
            }
        }
    };

    // ---------- relatório ----------

    private void save() {
        String name = "diagnostico-" + new SimpleDateFormat("HHmm", Locale.US).format(new Date()) + ".txt";
        File dir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS);
        try {
            dir.mkdirs();
            write(new File(dir, name));
        } catch (Exception e) {
            dir = getExternalFilesDir(null);
            try {
                write(new File(dir, name));
            } catch (Exception e2) {
                log("Não consegui salvar: " + e2.getMessage() + ". Tire fotos do texto.");
                return;
            }
        }
        log("Salvo em " + new File(dir, name));
        open(Intent.createChooser(new Intent(Intent.ACTION_SEND).setType("text/plain")
                .putExtra(Intent.EXTRA_TEXT, report.toString()), "Enviar relatório"));
    }

    private void write(File f) throws IOException {
        try (FileOutputStream o = new FileOutputStream(f)) {
            o.write(report.toString().getBytes("UTF-8"));
        }
    }
}
