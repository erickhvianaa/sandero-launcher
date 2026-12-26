package br.com.sandero.multisense;

import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.hardware.usb.UsbConstants;
import android.hardware.usb.UsbDevice;
import android.hardware.usb.UsbDeviceConnection;
import android.hardware.usb.UsbEndpoint;
import android.hardware.usb.UsbInterface;
import android.hardware.usb.UsbManager;
import android.os.SystemClock;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/** Porta serial USB mínima (FTDI, CH340, CP210x, PL2303 e CDC) para adaptadores ELM327 USB, sem bibliotecas externas. */
class UsbObd {
    private static final String ACTION_PERM = "br.com.sandero.multisense.USB_PERM";
    static final int FTDI = 1, CH34X = 2, CP210X = 3, PL2303 = 4, CDC = 5;

    UsbManager mgr;
    UsbDevice dev;
    UsbDeviceConnection conn;
    UsbEndpoint inEp, outEp;
    int type, ctrlIface = 0, maxPacket = 64;
    volatile boolean closed = false;
    String error = "";
    String name = "";

    private final byte[] ring = new byte[16384];
    private int rHead = 0, rTail = 0, rCount = 0;
    private final Object lock = new Object();
    private Thread reader;

    final InputStream in = new InputStream() {
        @Override
        public int available() throws IOException {
            synchronized (lock) {
                if (closed && rCount == 0) throw new IOException("USB desconectado");
                return rCount;
            }
        }

        @Override
        public int read() throws IOException {
            synchronized (lock) {
                while (rCount == 0) {
                    if (closed) throw new IOException("USB desconectado");
                    try {
                        lock.wait(200);
                    } catch (InterruptedException e) {
                        throw new IOException("interrompido");
                    }
                }
                int b = ring[rHead] & 0xFF;
                rHead = (rHead + 1) % ring.length;
                rCount--;
                return b;
            }
        }
    };

    final OutputStream out = new OutputStream() {
        @Override
        public void write(int b) throws IOException {
            write(new byte[]{(byte) b}, 0, 1);
        }

        @Override
        public void write(byte[] b, int off, int len) throws IOException {
            if (closed) throw new IOException("USB desconectado");
            byte[] d = new byte[len];
            System.arraycopy(b, off, d, 0, len);
            int sent = 0;
            while (sent < len) {
                int n = conn.bulkTransfer(outEp, d, sent, Math.min(len - sent, 512), 1500);
                if (n <= 0) throw new IOException("falha ao enviar pela USB");
                sent += n;
            }
        }
    };

    static boolean supported(UsbDevice d) {
        int v = d.getVendorId();
        if (v == 0x0403 || v == 0x1A86 || v == 0x10C4 || v == 0x067B) return true;
        for (int i = 0; i < d.getInterfaceCount(); i++) {
            int c = d.getInterface(i).getInterfaceClass();
            if (c == UsbConstants.USB_CLASS_CDC_DATA || c == UsbConstants.USB_CLASS_COMM) return true;
        }
        return false;
    }

    /** Abre o primeiro adaptador serial USB; pede permissão e espera a resposta. */
    static UsbObd open(Context ctx, int baud) throws Exception {
        UsbManager m = (UsbManager) ctx.getSystemService(Context.USB_SERVICE);
        UsbDevice found = null;
        for (UsbDevice d : m.getDeviceList().values()) {
            if (supported(d)) {
                found = d;
                break;
            }
        }
        if (found == null) throw new IOException("Nenhum adaptador USB encontrado");
        if (!m.hasPermission(found)) {
            final CountDownLatch latch = new CountDownLatch(1);
            BroadcastReceiver rx = new BroadcastReceiver() {
                @Override
                public void onReceive(Context c, Intent i) {
                    latch.countDown();
                }
            };
            ctx.registerReceiver(rx, new IntentFilter(ACTION_PERM));
            try {
                PendingIntent pi = PendingIntent.getBroadcast(ctx, 0, new Intent(ACTION_PERM), PendingIntent.FLAG_UPDATE_CURRENT);
                m.requestPermission(found, pi);
                latch.await(30, TimeUnit.SECONDS);
            } finally {
                try {
                    ctx.unregisterReceiver(rx);
                } catch (Exception ignored) {
                }
            }
            if (!m.hasPermission(found)) throw new IOException("Permissão USB negada");
        }
        UsbObd u = new UsbObd();
        u.mgr = m;
        u.dev = found;
        u.name = String.format("%04X:%04X", found.getVendorId(), found.getProductId());
        u.setup();
        u.startReader();
        if (baud > 0) {
            u.setBaud(baud);
        } else {
            int[] tries = {38400, 115200, 9600, 500000, 57600};
            boolean ok = false;
            for (int b : tries) {
                u.setBaud(b);
                if (u.probe()) {
                    ok = true;
                    break;
                }
            }
            if (!ok) {
                u.close();
                throw new IOException("O adaptador USB não respondeu em nenhuma velocidade");
            }
        }
        return u;
    }

    private boolean probe() {
        try {
            synchronized (lock) {
                rHead = rTail = rCount = 0;
            }
            out.write("ATZ\r".getBytes("US-ASCII"));
            long end = SystemClock.elapsedRealtime() + 2500;
            StringBuilder sb = new StringBuilder();
            while (SystemClock.elapsedRealtime() < end) {
                if (in.available() > 0) {
                    int ch = in.read();
                    sb.append((char) ch);
                    String s = sb.toString().toUpperCase();
                    if (s.contains("ELM") || s.contains("OK") || s.indexOf('>') >= 0) return true;
                } else {
                    Thread.sleep(40);
                }
            }
        } catch (Exception ignored) {
        }
        return false;
    }

    private void setup() throws Exception {
        int v = dev.getVendorId();
        type = v == 0x0403 ? FTDI : v == 0x1A86 ? CH34X : v == 0x10C4 ? CP210X : v == 0x067B ? PL2303 : CDC;
        conn = mgr.openDevice(dev);
        if (conn == null) throw new IOException("Não foi possível abrir o USB");
        UsbInterface dataIf = null;
        if (type == CDC) {
            UsbInterface ctrl = null;
            for (int i = 0; i < dev.getInterfaceCount(); i++) {
                UsbInterface f = dev.getInterface(i);
                if (f.getInterfaceClass() == UsbConstants.USB_CLASS_COMM) ctrl = f;
                if (f.getInterfaceClass() == UsbConstants.USB_CLASS_CDC_DATA) dataIf = f;
            }
            if (ctrl != null) {
                conn.claimInterface(ctrl, true);
                ctrlIface = ctrl.getId();
            }
        } else {
            for (int i = 0; i < dev.getInterfaceCount() && dataIf == null; i++) {
                UsbInterface f = dev.getInterface(i);
                for (int e = 0; e < f.getEndpointCount(); e++) {
                    if (f.getEndpoint(e).getType() == UsbConstants.USB_ENDPOINT_XFER_BULK) {
                        dataIf = f;
                        break;
                    }
                }
            }
        }
        if (dataIf == null) throw new IOException("Interface de dados USB não encontrada");
        if (!conn.claimInterface(dataIf, true)) throw new IOException("USB ocupado por outro app");
        for (int e = 0; e < dataIf.getEndpointCount(); e++) {
            UsbEndpoint ep = dataIf.getEndpoint(e);
            if (ep.getType() != UsbConstants.USB_ENDPOINT_XFER_BULK) continue;
            if (ep.getDirection() == UsbConstants.USB_DIR_IN) inEp = ep;
            else outEp = ep;
        }
        if (inEp == null || outEp == null) throw new IOException("Endpoints USB não encontrados");
        maxPacket = Math.max(8, inEp.getMaxPacketSize());
        switch (type) {
            case FTDI:
                ctl(0x40, 0, 0, 0);
                ctl(0x40, 2, 0, 0);
                ctl(0x40, 4, 8, 0);
                ctl(0x40, 9, 2, 0);
                ctl(0x40, 1, 0x0303, 0);
                break;
            case CH34X: {
                byte[] b = new byte[8];
                conn.controlTransfer(0xC0, 0x5F, 0, 0, b, 8, 1000);
                ctl(0x40, 0xA1, 0, 0);
                ctl(0x40, 0x9A, 0x2518, 0x50);
                conn.controlTransfer(0xC0, 0x95, 0x2518, 0, b, 8, 1000);
                ctl(0x40, 0x9A, 0x2518, 0xC3);
                ctl(0x40, 0xA1, 0x501F, 0xD90A);
                ctl(0x40, 0xA4, ~(0x20 | 0x40) & 0xFF, 0);
                break;
            }
            case CP210X:
                ctl(0x41, 0x00, 1, 0);
                ctl(0x41, 0x03, 0x0800, 0);
                ctl(0x41, 0x07, 0x0303, 0);
                break;
            case PL2303: {
                byte[] b = new byte[1];
                conn.controlTransfer(0xC0, 1, 0x8484, 0, b, 1, 1000);
                ctl(0x40, 1, 0x0404, 0);
                conn.controlTransfer(0xC0, 1, 0x8484, 0, b, 1, 1000);
                conn.controlTransfer(0xC0, 1, 0x8383, 0, b, 1, 1000);
                conn.controlTransfer(0xC0, 1, 0x8484, 0, b, 1, 1000);
                ctl(0x40, 1, 0x0404, 1);
                conn.controlTransfer(0xC0, 1, 0x8484, 0, b, 1, 1000);
                conn.controlTransfer(0xC0, 1, 0x8383, 0, b, 1, 1000);
                ctl(0x40, 1, 0, 1);
                ctl(0x40, 1, 1, 0);
                ctl(0x40, 1, 2, 0x44);
                ctl(0x21, 0x22, 3, 0);
                break;
            }
            default:
                ctl(0x21, 0x22, 3, ctrlIface);
        }
    }

    private int ctl(int rt, int req, int val, int idx) {
        return conn.controlTransfer(rt, req, val, idx, null, 0, 1000);
    }

    void setBaud(int baud) {
        switch (type) {
            case FTDI: {
                int divisor = 24000000 / baud;
                int best = 0, bestDiff = 0;
                int[] frac = {0, 3, 2, 4, 1, 5, 6, 7};
                for (int i = 0; i < 2; i++) {
                    int t = divisor + i;
                    if (t <= 8) t = 8;
                    else if (divisor < 16) t = 16;
                    else if (t > 0x1FFFF) t = 0x1FFFF;
                    int est = (24000000 + t / 2) / t;
                    int diff = Math.abs(baud - est);
                    if (i == 0 || diff < bestDiff) {
                        best = t;
                        bestDiff = diff;
                        if (diff == 0) break;
                    }
                }
                long enc = (best >> 3) | ((long) frac[best & 7] << 14);
                if (enc == 1) enc = 0;
                else if (enc == 0x4001) enc = 1;
                ctl(0x40, 3, (int) (enc & 0xFFFF), (int) ((enc >> 16) & 0xFFFF));
                break;
            }
            case CH34X: {
                long factor = 1532620800L / baud;
                int div = 3;
                while (factor > 0xFFF0 && div > 0) {
                    factor >>= 3;
                    div--;
                }
                factor = 0x10000 - factor;
                int a = (int) ((factor & 0xFF00) | div | 0x80);
                int b = (int) (factor & 0xFF);
                ctl(0x40, 0x9A, 0x1312, a);
                ctl(0x40, 0x9A, 0x0F2C, b);
                break;
            }
            case CP210X: {
                byte[] d = {(byte) baud, (byte) (baud >> 8), (byte) (baud >> 16), (byte) (baud >> 24)};
                conn.controlTransfer(0x41, 0x1E, 0, 0, d, 4, 1000);
                break;
            }
            default: {
                byte[] d = {(byte) baud, (byte) (baud >> 8), (byte) (baud >> 16), (byte) (baud >> 24), 0, 0, 8};
                conn.controlTransfer(0x21, 0x20, 0, type == CDC ? ctrlIface : 0, d, 7, 1000);
            }
        }
    }

    private void startReader() {
        reader = new Thread(() -> {
            byte[] tmp = new byte[4096];
            long lastCheck = SystemClock.elapsedRealtime();
            while (!closed) {
                int n = conn.bulkTransfer(inEp, tmp, tmp.length, 100);
                if (n > 0) {
                    synchronized (lock) {
                        if (type == FTDI) {
                            for (int p = 0; p < n; p += maxPacket) {
                                int end = Math.min(n, p + maxPacket);
                                for (int k = p + 2; k < end; k++) put(tmp[k]);
                            }
                        } else {
                            for (int k = 0; k < n; k++) put(tmp[k]);
                        }
                        lock.notifyAll();
                    }
                } else {
                    long now = SystemClock.elapsedRealtime();
                    if (now - lastCheck > 1000) {
                        lastCheck = now;
                        if (!mgr.getDeviceList().containsKey(dev.getDeviceName())) {
                            closed = true;
                            synchronized (lock) {
                                lock.notifyAll();
                            }
                        }
                    }
                }
            }
        }, "usb-obd-reader");
        reader.setDaemon(true);
        reader.start();
    }

    private void put(byte b) {
        if (rCount == ring.length) return;
        ring[rTail] = b;
        rTail = (rTail + 1) % ring.length;
        rCount++;
    }

    void close() {
        closed = true;
        synchronized (lock) {
            lock.notifyAll();
        }
        try {
            if (reader != null) reader.join(300);
        } catch (InterruptedException ignored) {
        }
        try {
            if (conn != null) {
                for (int i = 0; i < dev.getInterfaceCount(); i++) conn.releaseInterface(dev.getInterface(i));
                conn.close();
            }
        } catch (Exception ignored) {
        }
    }
}
