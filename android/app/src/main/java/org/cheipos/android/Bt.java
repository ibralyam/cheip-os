package org.cheipos.android;

import android.annotation.SuppressLint;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothManager;
import android.content.*;
import android.database.Cursor;
import android.net.Uri;
import android.net.wifi.ScanResult;
import android.net.wifi.WifiManager;
import android.os.Binder;
import android.os.ParcelFileDescriptor;
import android.util.Log;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.util.*;

/**
 * Android's Bluetooth for broker.sh, answered the way bluetoothctl prints:
 * content read --uri content://org.cheipos.android.bt/paired (devices,
 * connected, scan/SECONDS, pair/MAC, connect/MAC, info/MAC, remove/MAC).
 */
@SuppressLint("MissingPermission")
public final class Bt extends ContentProvider {
    // what the last scans saw: address -> name
    private final Map<String, String> found = new LinkedHashMap<>();

    @Override public ParcelFileDescriptor openFile(Uri uri, String mode) throws FileNotFoundException {
        if (Binder.getCallingUid() != 0) throw new SecurityException("root only");
        List<String> p = uri.getPathSegments();
        String cmd = p.isEmpty() ? "" : p.get(0);
        String arg = p.size() > 1 ? p.get(1) : "";
        long caller = Binder.clearCallingIdentity();
        try {
            ParcelFileDescriptor[] pipe = ParcelFileDescriptor.createPipe();
            new Thread(() -> {
                try (OutputStream out = new ParcelFileDescriptor.AutoCloseOutputStream(pipe[1])) {
                    out.write(answer(cmd, arg).getBytes(StandardCharsets.UTF_8));
                } catch (Exception e) {
                    Log.w("CheipOS", "bluetooth " + cmd, e);
                }
            }).start();
            return pipe[0];
        } catch (IOException e) {
            throw new FileNotFoundException(e.getMessage());
        } finally {
            Binder.restoreCallingIdentity(caller);
        }
    }

    private String answer(String cmd, String arg) throws Exception {
        BluetoothAdapter a = getContext().getSystemService(BluetoothManager.class).getAdapter();
        if (a == null) return "";
        StringBuilder out = new StringBuilder();
        switch (cmd) {
            case "paired":
                for (BluetoothDevice d : a.getBondedDevices()) line(out, d.getAddress(), d.getName());
                break;
            case "connected":
                for (BluetoothDevice d : a.getBondedDevices()) {
                    if (connected(d)) line(out, d.getAddress(), d.getName());
                }
                break;
            case "devices": {
                Map<String, String> all = new LinkedHashMap<>();
                synchronized (found) { all.putAll(found); }
                for (BluetoothDevice d : a.getBondedDevices()) all.put(d.getAddress(), d.getName());
                for (Map.Entry<String, String> e : all.entrySet()) line(out, e.getKey(), e.getValue());
                break;
            }
            case "wifi":
                wifi(out);
                break;
            case "scan":
                scan(a, Math.min(30, Integer.parseInt(arg)));
                break;
            case "pair":
            case "connect": {
                BluetoothDevice d = a.getRemoteDevice(arg.toUpperCase(Locale.ROOT));
                a.cancelDiscovery();
                if (d.getBondState() != BluetoothDevice.BOND_BONDED) d.createBond();
                for (int i = 0; i < 50 && d.getBondState() != BluetoothDevice.BOND_BONDED; i++) Thread.sleep(500);
                if (d.getBondState() == BluetoothDevice.BOND_BONDED) {
                    // Android connects a paired headset or speaker by itself
                    out.append("Pairing successful\nConnection successful\n");
                }
                break;
            }
            case "info": {
                BluetoothDevice d = a.getRemoteDevice(arg.toUpperCase(Locale.ROOT));
                out.append("Paired: ").append(d.getBondState() == BluetoothDevice.BOND_BONDED ? "yes" : "no")
                        .append("\nConnected: ").append(connected(d) ? "yes" : "no").append('\n');
                break;
            }
            case "remove":
                BluetoothDevice.class.getMethod("removeBond").invoke(a.getRemoteDevice(arg.toUpperCase(Locale.ROOT)));
                break;
            default:
        }
        return out.toString();
    }

    private static void line(StringBuilder out, String address, String name) {
        out.append("Device ").append(address).append(' ')
                .append(name == null ? address.replace(':', '-') : name.replace('\n', ' ')).append('\n');
    }

    private static boolean connected(BluetoothDevice d) {
        try {
            return (Boolean) BluetoothDevice.class.getMethod("isConnected").invoke(d);
        } catch (ReflectiveOperationException e) {
            return false;
        }
    }

    /** As `nmcli -t -f IN-USE,SSID,SIGNAL,SECURITY dev wifi list` prints. */
    @SuppressWarnings("deprecation")
    private void wifi(StringBuilder out) throws InterruptedException {
        WifiManager w = getContext().getSystemService(WifiManager.class);
        w.startScan();
        Thread.sleep(3000);
        String now = w.getConnectionInfo().getBSSID();
        Map<String, String> best = new LinkedHashMap<>();
        List<ScanResult> all = new ArrayList<>(w.getScanResults());
        all.sort((x, y) -> y.level - x.level);
        for (ScanResult r : all) {
            if (r.SSID == null || r.SSID.isEmpty()) continue;
            boolean used = r.BSSID.equals(now);
            if (best.containsKey(r.SSID) && !used) continue;
            String caps = r.capabilities;
            boolean locked = caps.contains("WPA") || caps.contains("RSN") || caps.contains("SAE") || caps.contains("WEP");
            best.put(r.SSID, (used ? "*" : " ") + ":" + r.SSID.replace("\\", "\\\\").replace(":", "\\:").replace('\n', ' ')
                    + ":" + Math.max(0, Math.min(100, 2 * (r.level + 100))) + ":" + (locked ? "WPA2" : ""));
        }
        for (String l : best.values()) out.append(l).append('\n');
    }

    private void scan(BluetoothAdapter a, int seconds) throws InterruptedException {
        BroadcastReceiver r = new BroadcastReceiver() {
            @Override public void onReceive(Context c, Intent i) {
                BluetoothDevice d = i.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE);
                if (d != null) synchronized (found) { found.put(d.getAddress(), d.getName()); }
            }
        };
        // a broadcast of the system: exported, or newer Android drops it
        if (android.os.Build.VERSION.SDK_INT >= 33) {
            getContext().registerReceiver(r, new IntentFilter(BluetoothDevice.ACTION_FOUND), Context.RECEIVER_EXPORTED);
        } else {
            getContext().registerReceiver(r, new IntentFilter(BluetoothDevice.ACTION_FOUND));
        }
        try {
            a.startDiscovery();
            Thread.sleep(seconds * 1000L);
        } finally {
            a.cancelDiscovery();
            getContext().unregisterReceiver(r);
        }
    }

    @Override public boolean onCreate() { return true; }
    @Override public Cursor query(Uri u, String[] p, String s, String[] a, String o) { return null; }
    @Override public String getType(Uri u) { return null; }
    @Override public Uri insert(Uri u, ContentValues v) { return null; }
    @Override public int delete(Uri u, String s, String[] a) { return 0; }
    @Override public int update(Uri u, ContentValues v, String s, String[] a) { return 0; }
}
