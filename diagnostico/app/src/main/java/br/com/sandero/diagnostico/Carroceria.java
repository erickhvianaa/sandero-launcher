package br.com.sandero.diagnostico;

import android.app.Activity;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothSocket;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.TextView;

import java.io.IOException;
import java.util.*;

/**
 * Descobre se o ELM327 enxerga setas, alerta, portas etc.
 * Só lê: serviços 21/22 da UCH (mais 10 C0, que abre a sessão de diagnóstico) e escuta do CAN.
 */
class Carroceria {
    interface Log {
        void line(String s);
    }

    private static final String[][] STEPS = {
            {"Tudo desligado", "Chave ligada, motor desligado, freio de mão puxado, portas e porta-malas fechados, seta, alerta e farol desligados."},
            {"Seta esquerda", "Ligue a seta para a ESQUERDA e deixe piscando."},
            {"Seta direita", "Ligue a seta para a DIREITA e deixe piscando."},
            {"Pisca-alerta", "Desligue a seta e ligue o PISCA-ALERTA."},
            {"Porta do motorista", "Desligue o alerta e abra SÓ a porta do motorista."},
            {"Porta do passageiro", "Abra SÓ a porta do passageiro da frente."},
            {"Porta traseira", "Abra SÓ uma porta de trás."},
            {"Porta-malas", "Feche as portas e abra o porta-malas."},
            {"Farol baixo", "Feche tudo e ligue o farol baixo."},
            {"Freio de mão solto", "Desligue o farol, PISE NO FREIO e solte o freio de mão. Só em lugar plano."},
    };

    private final Activity activity;
    private final LinearLayout content;
    private final Log out;
    private volatile int run;
    private volatile BluetoothSocket socket;

    private final List<String> ids = new ArrayList<>();
    private Map<String, List<Set<String>>> baseUch, baseCan;
    private int step;

    Carroceria(Activity a, LinearLayout content, Log out) {
        activity = a;
        this.content = content;
        this.out = out;
    }

    void stop() {
        run++;
        activity.getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        BluetoothSocket s = socket;
        socket = null;
        try {
            if (s != null) s.close();
        } catch (IOException ignored) {
        }
    }

    void start() {
        stop();
        ids.clear();
        baseUch = null;
        baseCan = null;
        step = 0;
        content.removeAllViews();
        BluetoothAdapter bt = BluetoothAdapter.getDefaultAdapter();
        if (bt == null || !bt.isEnabled()) {
            text("Ligue o Bluetooth e toque de novo no menu.");
            return;
        }
        bt.cancelDiscovery();
        text("Carro PARADO, chave ligada. Toque no seu adaptador OBD:");
        for (BluetoothDevice d : bt.getBondedDevices()) {
            button(d.getName() + "\n" + d.getAddress(), () -> connect(d));
        }
    }

    // ---------- tela ----------

    private void text(String s) {
        TextView t = new TextView(activity);
        t.setTextSize(19);
        t.setPadding(8, 8, 8, 16);
        t.setText(s);
        content.addView(t);
    }

    private void button(String s, Runnable r) {
        Button b = new Button(activity);
        b.setText(s);
        b.setAllCaps(false);
        b.setTextSize(18);
        b.setMinHeight(72);
        b.setOnClickListener(v -> r.run());
        content.addView(b);
    }

    private void ui(int mine, Runnable r) {
        activity.runOnUiThread(() -> {
            if (mine == run) r.run();
        });
    }

    private void busy(String s) {
        content.removeAllViews();
        text(s);
        button("Cancelar", () -> {
            stop();
            content.removeAllViews();
            text("Teste cancelado.");
        });
    }

    private void status(int mine, String s) {
        ui(mine, () -> {
            if (content.getChildCount() > 0) ((TextView) content.getChildAt(0)).setText(s);
        });
    }

    private void fail(int mine, Throwable e) {
        ui(mine, () -> {
            out.line("Erro: " + e.getMessage());
            stop();
            content.removeAllViews();
            text("A ligação com o OBD falhou. Feche a launcher por um instante e tente de novo.");
            button("Tentar de novo", this::start);
        });
    }

    // ---------- ELM327 ----------

    private String ask(String cmd, int timeout) throws Exception {
        BluetoothSocket s = socket;
        if (s == null) throw new IOException("parado");
        while (s.getInputStream().available() > 0) s.getInputStream().read();
        s.getOutputStream().write((cmd + "\r").getBytes("US-ASCII"));
        StringBuilder sb = new StringBuilder();
        long end = System.currentTimeMillis() + timeout;
        while (System.currentTimeMillis() < end) {
            if (s.getInputStream().available() > 0) {
                int c = s.getInputStream().read();
                if (c == '>') break;
                sb.append((char) c);
            } else Thread.sleep(5);
        }
        return sb.toString().trim();
    }

    /** Junta as linhas (inclusive respostas longas "0:", "1:") num texto hexadecimal. */
    private static String hex(String answer) {
        StringBuilder sb = new StringBuilder();
        String[] lines = answer.split("[\r\n]+");
        boolean longAnswer = answer.contains(":");
        for (String l : lines) {
            l = l.replace(" ", "");
            if (longAnswer) {
                int p = l.indexOf(':');
                if (p < 0) continue;
                l = l.substring(p + 1);
            }
            if (l.matches("[0-9A-F]+")) sb.append(l);
        }
        return sb.toString();
    }

    /** Lê um identificador ("21xx" ou "22xxxx"). Devolve os dados ou null. */
    private String read(String id) throws Exception {
        String h = hex(ask(id, 1500));
        String ok = (id.startsWith("21") ? "61" : "62") + id.substring(2);
        return h.startsWith(ok) ? h.substring(ok.length()) : null;
    }

    private void uchMode() throws Exception {
        for (String c : new String[]{"ATCAF1", "ATH0", "ATSH745", "ATCRA765",
                "ATFCSH745", "ATFCSD300000", "ATFCSM1"}) ask(c, 1500);
    }

    private void connect(BluetoothDevice d) {
        final int mine = ++run;
        activity.getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        busy("Conectando no OBD…");
        out.line("\n== CARROCERIA (só leitura) ==\nOBD: " + d.getName());
        new Thread(() -> {
            try {
                Thread.sleep(3500);
                UUID spp = UUID.fromString("00001101-0000-1000-8000-00805F9B34FB");
                Exception last = null;
                for (int a = 0; a < 4 && mine == run; a++) {
                    BluetoothSocket s = a == 0 ? (BluetoothSocket) d.getClass()
                            .getMethod("createRfcommSocket", int.class).invoke(d, 1)
                            : a == 1 ? d.createInsecureRfcommSocketToServiceRecord(spp)
                            : d.createRfcommSocketToServiceRecord(spp);
                    socket = s;
                    try {
                        s.connect();
                        last = null;
                        break;
                    } catch (Exception e) {
                        last = e;
                        s.close();
                        Thread.sleep(1500);
                    }
                }
                if (last != null) throw last;
                ask("ATZ", 3000);
                for (String c : new String[]{"ATE0", "ATL0", "ATS0", "ATH0", "ATSP6"}) ask(c, 1500);
                out.line("Motor (0100): " + ask("0100", 8000));
                out.line("Protocolo: " + ask("ATDPN", 1500));
                uchMode();
                out.line("UCH, abrir sessão (10C0): " + ask("10C0", 3000));
                scan(mine);
                ui(mine, this::showStep);
            } catch (Throwable e) {
                fail(mine, e);
            }
        }).start();
    }

    private void scan(int mine) throws Exception {
        List<String> all = new ArrayList<>();
        for (int i = 1; i <= 0xFF; i++) all.add(String.format("21%02X", i));
        for (int i = 0; i <= 0x0FFF; i++) all.add(String.format("22%04X", i));
        for (int i = 0x2000; i <= 0x20FF; i++) all.add(String.format("22%04X", i));
        int silent = 0;
        for (int i = 0; i < all.size() && mine == run && ids.size() < 120; i++) {
            String id = all.get(i);
            if (i % 20 == 0) {
                status(mine, "Procurando informações na UCH… " + (i * 100 / all.size())
                        + "%\nAchadas: " + ids.size() + "\nPode levar uns 6 minutos. Não precisa fazer nada.");
                ask("10C0", 1500);
            }
            String answer = ask(id, 1500);
            silent = answer.contains("NO DATA") || answer.length() == 0 ? silent + 1 : 0;
            if (silent >= 30) {
                out.line("A UCH parou de responder em " + id);
                break;
            }
            String h = hex(answer);
            String ok = (id.startsWith("21") ? "61" : "62") + id.substring(2);
            if (h.startsWith(ok)) {
                ids.add(id);
                out.line(id + " = " + h.substring(ok.length()));
            }
        }
        out.line("UCH: " + ids.size() + " informações responderam");
    }

    // ---------- passos ----------

    private void showStep() {
        content.removeAllViews();
        if (step >= STEPS.length) {
            stop();
            text("Pronto! Desligue o que ficou ligado, puxe o freio de mão e toque em \"Salvar relatório\" no menu.");
            out.line("== FIM DO TESTE DA CARROCERIA ==");
            return;
        }
        text("Passo " + (step + 1) + " de " + STEPS.length + ": " + STEPS[step][0] + "\n\n" + STEPS[step][1]);
        button("Pronto, gravar", this::record);
        if (step > 0) button("Pular este", () -> {
            step++;
            showStep();
        });
    }

    private static void collect(Map<String, List<Set<String>>> m, String key, String data) {
        List<Set<String>> bytes = m.get(key);
        if (bytes == null) m.put(key, bytes = new ArrayList<>());
        for (int i = 0; i * 2 + 2 <= data.length(); i++) {
            if (bytes.size() <= i) bytes.add(new TreeSet<>());
            bytes.get(i).add(data.substring(i * 2, i * 2 + 2));
        }
    }

    private void record() {
        final int mine = run, current = step;
        busy("Gravando \"" + STEPS[current][0] + "\"… mantenha assim.");
        new Thread(() -> {
            try {
                Map<String, List<Set<String>>> uch = new LinkedHashMap<>(), can = new TreeMap<>();
                uchMode();
                int rounds = current == 0 ? 5 : 4;
                for (int r = 0; r < rounds && mine == run; r++) {
                    ask("10C0", 1500);
                    for (String id : ids) {
                        String data = read(id);
                        if (data != null) collect(uch, id, data);
                    }
                }
                status(mine, "Escutando o carro… mantenha assim.");
                listen(mine, can, current == 0 ? 12000 : 8000);
                if (mine != run) return;
                out.line("\n-- " + STEPS[current][0] + " --");
                if (current == 0) {
                    baseUch = uch;
                    baseCan = can;
                    out.line("Base gravada. Quadros CAN vistos: " + can.size() + " " + can.keySet());
                } else {
                    int n = diff("UCH", baseUch, uch) + diff("CAN", baseCan, can);
                    if (n == 0) out.line("Nada mudou.");
                }
                ui(mine, () -> {
                    step++;
                    showStep();
                });
            } catch (Throwable e) {
                fail(mine, e);
            }
        }).start();
    }

    /** Escuta passiva (sem responder no barramento). */
    private void listen(int mine, Map<String, List<Set<String>>> can, int millis) throws Exception {
        for (String c : new String[]{"ATFCSM0", "ATAR", "ATCAF0", "ATH1", "ATCSM1"}) ask(c, 1500);
        long end = System.currentTimeMillis() + millis;
        while (System.currentTimeMillis() < end && mine == run) {
            String got = monitor(1500);
            for (String l : got.split("[\r\n]+")) {
                l = l.replace(" ", "");
                if (l.length() >= 5 && l.length() <= 19 && l.length() % 2 == 1 && l.matches("[0-9A-F]+"))
                    collect(can, l.substring(0, 3), l.substring(3));
            }
        }
    }

    /** ATMA não devolve ">" sozinho: um único caractere interrompe (sem Enter, que repetiria o comando). */
    private String monitor(int millis) throws Exception {
        BluetoothSocket s = socket;
        if (s == null) throw new IOException("parado");
        while (s.getInputStream().available() > 0) s.getInputStream().read();
        s.getOutputStream().write("ATMA\r".getBytes("US-ASCII"));
        StringBuilder sb = new StringBuilder();
        long stopAt = System.currentTimeMillis() + millis, giveUp = stopAt + 1500;
        boolean stopped = false;
        while (System.currentTimeMillis() < giveUp) {
            if (!stopped && System.currentTimeMillis() >= stopAt) {
                s.getOutputStream().write('X');
                stopped = true;
            }
            if (s.getInputStream().available() > 0) {
                int c = s.getInputStream().read();
                if (c == '>') break;
                sb.append((char) c);
            } else Thread.sleep(2);
        }
        return sb.toString();
    }

    /** Mostra bytes que assumiram um valor que não existia na base (ignora contadores). */
    private int diff(String kind, Map<String, List<Set<String>>> base, Map<String, List<Set<String>>> now) {
        int n = 0;
        for (Map.Entry<String, List<Set<String>>> e : now.entrySet()) {
            List<Set<String>> b = base.get(e.getKey());
            if (b == null) continue;
            for (int i = 0; i < e.getValue().size() && i < b.size(); i++) {
                Set<String> before = b.get(i);
                if (before.size() > 2 || before.containsAll(e.getValue().get(i))) continue;
                out.line(kind + " " + e.getKey() + " byte " + (i + 1) + ": " + before + " → " + e.getValue().get(i));
                n++;
            }
        }
        return n;
    }
}
