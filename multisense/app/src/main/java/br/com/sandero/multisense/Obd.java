package br.com.sandero.multisense;

import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothSocket;
import android.content.Context;

import java.io.InputStream;
import java.io.OutputStream;
import java.util.Locale;
import java.util.UUID;

/** Leitura simples de um ELM327 (USB ou Bluetooth pareado): velocidade, temperatura do motor e combustível. */
class Obd implements Runnable {
    volatile int speed = -1, temp = -999, fuel = -1, rpm = -1;
    volatile float volts = -1;
    volatile String status = "desligado";
    private volatile boolean run = true;
    private final Context ctx;

    final String mode, address;

    Obd(Context c, String mode, String address) {
        this.mode = mode;
        this.address = address;
        ctx = c.getApplicationContext();
    }

    void stop() {
        run = false;
    }

    @Override
    public void run() {
        while (run) {
            UsbObd usb = null;
            BluetoothSocket sock = null;
            try {
                status = "procurando adaptador";
                InputStream in;
                OutputStream out;
                boolean useBt = "bt".equals(mode);
                if (!useBt) {
                    try {
                        usb = UsbObd.open(ctx, 0);
                    } catch (Exception noUsb) {
                        if ("usb".equals(mode)) throw noUsb;
                        useBt = true;
                    }
                }
                if (!useBt) {
                    in = usb.in;
                    out = usb.out;
                } else {
                    sock = bluetooth();
                    in = sock.getInputStream();
                    out = sock.getOutputStream();
                }
                for (String c : new String[]{"ATZ", "ATE0", "ATL0", "ATS0", "ATH0", "ATSP0"}) query(in, out, c, 2500);
                query(in, out, "0100", 12000);
                int cycle = 0, silent = 0;
                while (run) {
                    int s = value(query(in, out, "010D", 1500), "0D");
                    speed = s;
                    if (s >= 0) {
                        silent = 0;
                        status = "conectado";
                    } else if (++silent > 8) {
                        throw new Exception("sem resposta do carro");
                    }
                    if (cycle % 6 == 0) {
                        int t = value(query(in, out, "0105", 2500), "05");
                        if (t >= 0) temp = t - 40;
                        int f = value(query(in, out, "012F", 2500), "2F");
                        if (f >= 0) fuel = Math.round(f * 100f / 255f);
                        volts = voltage(query(in, out, "ATRV", 1500));
                    }
                    if (cycle % 3 == 1) {
                        rpm = word(query(in, out, "010C", 1500), "0C") / 4;
                    }
                    cycle++;
                    Thread.sleep(350);
                }
            } catch (Throwable e) {
                status = String.valueOf(e.getMessage());
                speed = -1;
                temp = -999;
                fuel = -1;
                rpm = -1;
                volts = -1;
            } finally {
                try {
                    if (usb != null) usb.close();
                    if (sock != null) sock.close();
                } catch (Exception ignored) {
                }
            }
            try {
                Thread.sleep(8000);
            } catch (InterruptedException e) {
                return;
            }
        }
    }

    private BluetoothSocket bluetooth() throws Exception {
        BluetoothAdapter a = BluetoothAdapter.getDefaultAdapter();
        if (a == null || !a.isEnabled()) throw new Exception("Bluetooth desligado");
        for (BluetoothDevice d : a.getBondedDevices()) {
            String n = String.valueOf(d.getName()).toUpperCase(Locale.US);
            boolean chosen = address.length() > 0 ? address.equals(d.getAddress())
                    : n.contains("OBD") || n.contains("ELM") || n.contains("V-LINK") || n.contains("VLINK");
            if (chosen) {
                BluetoothSocket s = d.createRfcommSocketToServiceRecord(UUID.fromString("00001101-0000-1000-8000-00805F9B34FB"));
                try {
                    s.connect();
                } catch (Exception e) {
                    s.close();
                    throw e;
                }
                return s;
            }
        }
        throw new Exception("nenhum adaptador OBD pareado");
    }

    private String query(InputStream in, OutputStream out, String cmd, int timeout) throws Exception {
        while (in.available() > 0) in.read();
        out.write((cmd + "\r").getBytes("US-ASCII"));
        out.flush();
        StringBuilder sb = new StringBuilder();
        long end = System.currentTimeMillis() + timeout;
        while (System.currentTimeMillis() < end && run) {
            if (in.available() > 0) {
                int c = in.read();
                if (c < 0 || c == '>') break;
                sb.append((char) c);
            } else {
                Thread.sleep(25);
            }
        }
        return sb.toString();
    }

    private float voltage(String r) {
        try {
            return Float.parseFloat(r.replaceAll("[^0-9.]", ""));
        } catch (Exception e) {
            return -1;
        }
    }

    /** Resposta de dois bytes; negativo quando o carro não informa. */
    private int word(String r, String pid) {
        String s = r.replaceAll("\\s", "").toUpperCase(Locale.US);
        int k = s.indexOf("41" + pid);
        if (k < 0 || s.length() < k + 8) return -4;
        try {
            return Integer.parseInt(s.substring(k + 4, k + 8), 16);
        } catch (Exception e) {
            return -4;
        }
    }

    private int value(String r, String pid) {
        String s = r.replaceAll("\\s", "").toUpperCase(Locale.US);
        int k = s.indexOf("41" + pid);
        if (k < 0 || s.length() < k + 6) return -1;
        try {
            return Integer.parseInt(s.substring(k + 4, k + 6), 16);
        } catch (Exception e) {
            return -1;
        }
    }
}
