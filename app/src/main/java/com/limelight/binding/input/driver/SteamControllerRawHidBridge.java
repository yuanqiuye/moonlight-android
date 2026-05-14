package com.limelight.binding.input.driver;

import android.Manifest;
import android.annotation.SuppressLint;
import android.annotation.TargetApi;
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
import android.bluetooth.le.ScanFilter;
import android.bluetooth.le.ScanResult;
import android.bluetooth.le.ScanSettings;
import android.content.Context;
import android.content.pm.PackageManager;
import android.os.Build;
import android.os.Handler;
import android.os.ParcelUuid;

import com.limelight.LimeLog;
import com.limelight.nvstream.NvConnection;
import com.limelight.nvstream.jni.MoonBridge;

import java.util.ArrayDeque;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

@SuppressLint({"MissingPermission", "InlinedApi"})
public class SteamControllerRawHidBridge {
    public interface ActiveMaskProvider {
        short getActiveGamepadMask(byte controllerNumber);
    }

    private static final UUID VALVE_SERVICE_UUID = UUID.fromString("100F6C32-1735-4313-B402-38567131E5F3");
    private static final UUID D0G_INPUT_UUID = UUID.fromString("100F6C33-1735-4313-B402-38567131E5F3");
    private static final UUID FEATURE_UUID = UUID.fromString("100F6C34-1735-4313-B402-38567131E5F3");
    private static final UUID TRITON_INPUT_UUID = UUID.fromString("100F6C7A-1735-4313-B402-38567131E5F3");
    private static final UUID CLIENT_CHARACTERISTIC_CONFIG_UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb");

    private static final int TRITON_OUTPUT_REPORT_ID_BASE = 0x35;
    private static final int MIN_TRITON_OUTPUT_REPORT_ID = 0x80;
    private static final int PERMISSION_REQUEST_CODE = 0x5343;

    private final Activity activity;
    private final NvConnection conn;
    private final Handler handler;
    private final ActiveMaskProvider activeMaskProvider;
    private final Map<Integer, BluetoothGattCharacteristic> outputCharacteristics = new HashMap<>();
    private final ArrayDeque<GattOperation> pendingGattOperations = new ArrayDeque<>();
    private final Set<Integer> unknownOutputReportIds = new HashSet<>();

    private BluetoothGatt currentGatt;
    private BluetoothLeScanner scanner;
    private BluetoothGattCharacteristic featureCharacteristic;
    private boolean started;
    private boolean streamingStarted;
    private boolean scanning;
    private boolean connected;
    private boolean arrivalSent;
    private boolean writeInFlight;
    private boolean permissionsRequested;
    private boolean rawUnsupportedLogged;
    private int permissionRetryCount;

    private final byte controllerNumber = 0;

    public SteamControllerRawHidBridge(Activity activity, NvConnection conn, Handler handler,
                                       ActiveMaskProvider activeMaskProvider) {
        this.activity = activity;
        this.conn = conn;
        this.handler = handler;
        this.activeMaskProvider = activeMaskProvider;
    }

    public void start() {
        if (handler.getLooper().getThread() == Thread.currentThread()) {
            startOnHandler();
            return;
        }

        handler.post(new Runnable() {
            @Override
            public void run() {
                startOnHandler();
            }
        });
    }

    public void stop() {
        stopOnHandler();
    }

    public boolean isStarted() {
        return started;
    }

    public void setStreamingStarted(final boolean streamingStarted) {
        handler.post(new Runnable() {
            @Override
            public void run() {
                SteamControllerRawHidBridge.this.streamingStarted = streamingStarted;
                if (!streamingStarted) {
                    arrivalSent = false;
                    rawUnsupportedLogged = false;
                }
                else {
                    maybeSendArrivalOnHandler();
                }
            }
        });
    }

    public void handleHostReport(short targetControllerNumber, byte reportType, byte[] reportData, byte reportLength) {
        if (targetControllerNumber != (controllerNumber & 0xFF) || reportData == null) {
            return;
        }

        int length = reportLength & 0xFF;
        if (length > reportData.length) {
            length = reportData.length;
        }
        if (length <= 0 || length > MoonBridge.LI_HID_MAX_REPORT_SIZE) {
            return;
        }

        final byte finalReportType = reportType;
        final byte[] finalReport = Arrays.copyOf(reportData, length);
        handler.post(new Runnable() {
            @Override
            public void run() {
                handleHostReportOnHandler(finalReportType, finalReport);
            }
        });
    }

    private void startOnHandler() {
        if (started && (currentGatt != null || scanning)) {
            return;
        }

        started = true;
        if (!hasRequiredPermissions()) {
            requestMissingPermissions();
            schedulePermissionRetryOnHandler();
            LimeLog.warning("Steam Controller raw HID bridge waiting for Bluetooth permissions");
            return;
        }
        permissionRetryCount = 0;

        BluetoothManager bluetoothManager = (BluetoothManager) activity.getSystemService(Context.BLUETOOTH_SERVICE);
        if (bluetoothManager == null) {
            LimeLog.warning("Steam Controller raw HID bridge unavailable: BluetoothManager missing");
            return;
        }

        BluetoothAdapter adapter = bluetoothManager.getAdapter();
        if (adapter == null || !adapter.isEnabled()) {
            LimeLog.warning("Steam Controller raw HID bridge unavailable: Bluetooth disabled");
            return;
        }

        for (BluetoothDevice device : bluetoothManager.getConnectedDevices(BluetoothProfile.GATT)) {
            if (isLikelySteamController(device)) {
                connectDeviceOnHandler(device);
                return;
            }
        }

        for (BluetoothDevice device : adapter.getBondedDevices()) {
            if (isLikelySteamController(device)) {
                connectDeviceOnHandler(device);
                return;
            }
        }

        startScanOnHandler(adapter);
    }

    private void stopOnHandler() {
        if (!started) {
            return;
        }

        started = false;
        streamingStarted = false;
        arrivalSent = false;
        connected = false;
        stopScanOnHandler();
        pendingGattOperations.clear();
        outputCharacteristics.clear();
        unknownOutputReportIds.clear();
        featureCharacteristic = null;
        writeInFlight = false;
        permissionRetryCount = 0;

        if (currentGatt != null) {
            currentGatt.disconnect();
            currentGatt.close();
            currentGatt = null;
        }
    }

    private boolean hasRequiredPermissions() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            return activity.checkSelfPermission(Manifest.permission.BLUETOOTH_SCAN) == PackageManager.PERMISSION_GRANTED &&
                    activity.checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED;
        }
        else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            return activity.checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED;
        }
        else {
            return true;
        }
    }

    private void requestMissingPermissions() {
        if (permissionsRequested || Build.VERSION.SDK_INT < Build.VERSION_CODES.M) {
            return;
        }

        permissionsRequested = true;
        final String[] permissions;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            permissions = new String[] {
                    Manifest.permission.BLUETOOTH_SCAN,
                    Manifest.permission.BLUETOOTH_CONNECT
            };
        }
        else {
            permissions = new String[] {
                    Manifest.permission.ACCESS_FINE_LOCATION
            };
        }

        activity.runOnUiThread(new Runnable() {
            @Override
            public void run() {
                activity.requestPermissions(permissions, PERMISSION_REQUEST_CODE);
            }
        });
    }

    private void schedulePermissionRetryOnHandler() {
        if (permissionRetryCount++ >= 30) {
            return;
        }

        handler.postDelayed(new Runnable() {
            @Override
            public void run() {
                if (!started || currentGatt != null || scanning) {
                    return;
                }

                if (hasRequiredPermissions()) {
                    startOnHandler();
                }
                else {
                    schedulePermissionRetryOnHandler();
                }
            }
        }, 1000);
    }

    private void startScanOnHandler(BluetoothAdapter adapter) {
        if (scanning || currentGatt != null) {
            return;
        }

        scanner = adapter.getBluetoothLeScanner();
        if (scanner == null) {
            LimeLog.warning("Steam Controller raw HID bridge unavailable: BluetoothLeScanner missing");
            return;
        }

        ScanFilter filter = new ScanFilter.Builder()
                .setServiceUuid(new ParcelUuid(VALVE_SERVICE_UUID))
                .build();
        ScanSettings settings = new ScanSettings.Builder()
                .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY)
                .build();

        scanner.startScan(Collections.singletonList(filter), settings, scanCallback);
        scanning = true;
        LimeLog.info("Steam Controller raw HID bridge scanning for Valve BLE service");
    }

    private void stopScanOnHandler() {
        if (scanning && scanner != null) {
            scanner.stopScan(scanCallback);
        }
        scanning = false;
        scanner = null;
    }

    private boolean isLikelySteamController(BluetoothDevice device) {
        String name = device.getName();
        return name != null && name.toLowerCase(Locale.US).contains("steam controller");
    }

    private void connectDeviceOnHandler(BluetoothDevice device) {
        if (!started || currentGatt != null) {
            return;
        }

        stopScanOnHandler();
        LimeLog.info("Steam Controller raw HID bridge connecting to " + device.getAddress());
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            currentGatt = device.connectGatt(activity, false, gattCallback, BluetoothDevice.TRANSPORT_LE);
        }
        else {
            currentGatt = device.connectGatt(activity, false, gattCallback);
        }
    }

    private void onDisconnectedOnHandler(BluetoothGatt gatt) {
        if (gatt != currentGatt) {
            gatt.close();
            return;
        }

        connected = false;
        arrivalSent = false;
        featureCharacteristic = null;
        outputCharacteristics.clear();
        unknownOutputReportIds.clear();
        pendingGattOperations.clear();
        writeInFlight = false;
        currentGatt.close();
        currentGatt = null;

        if (started) {
            BluetoothManager bluetoothManager = (BluetoothManager) activity.getSystemService(Context.BLUETOOTH_SERVICE);
            BluetoothAdapter adapter = bluetoothManager != null ? bluetoothManager.getAdapter() : null;
            if (adapter != null && adapter.isEnabled()) {
                startScanOnHandler(adapter);
            }
        }
    }

    private void discoverServicesOnHandler(BluetoothGatt gatt) {
        if (gatt != currentGatt) {
            return;
        }

        if (!gatt.discoverServices()) {
            LimeLog.warning("Steam Controller raw HID bridge failed to start service discovery");
            onDisconnectedOnHandler(gatt);
        }
    }

    private void onServicesDiscoveredOnHandler(BluetoothGatt gatt) {
        if (gatt != currentGatt) {
            return;
        }

        BluetoothGattService service = gatt.getService(VALVE_SERVICE_UUID);
        if (service == null) {
            LimeLog.warning("Steam Controller raw HID bridge connected device lacks Valve BLE service");
            onDisconnectedOnHandler(gatt);
            return;
        }

        featureCharacteristic = service.getCharacteristic(FEATURE_UUID);
        outputCharacteristics.clear();

        for (BluetoothGattCharacteristic characteristic : service.getCharacteristics()) {
            UUID uuid = characteristic.getUuid();
            if (D0G_INPUT_UUID.equals(uuid) || TRITON_INPUT_UUID.equals(uuid)) {
                enableNotificationsOnHandler(gatt, characteristic);
            }

            int reportId = tritonOutputReportIdFromUuid(uuid);
            if (reportId >= MIN_TRITON_OUTPUT_REPORT_ID) {
                outputCharacteristics.put(reportId, characteristic);
            }
        }

        connected = true;
        LimeLog.info("Steam Controller raw HID bridge discovered " + outputCharacteristics.size() + " output report characteristics");
        maybeSendArrivalOnHandler();
    }

    private int tritonOutputReportIdFromUuid(UUID uuid) {
        String uuidText = uuid.toString().toLowerCase(Locale.US);
        if (!uuidText.startsWith("100f6c") || uuidText.length() < 8) {
            return -1;
        }

        try {
            int suffix = Integer.parseInt(uuidText.substring(6, 8), 16);
            return suffix - TRITON_OUTPUT_REPORT_ID_BASE;
        } catch (NumberFormatException e) {
            return -1;
        }
    }

    private void enableNotificationsOnHandler(BluetoothGatt gatt, BluetoothGattCharacteristic characteristic) {
        if (!gatt.setCharacteristicNotification(characteristic, true)) {
            LimeLog.warning("Steam Controller raw HID bridge failed to enable local notification for " + characteristic.getUuid());
            return;
        }

        BluetoothGattDescriptor cccd = characteristic.getDescriptor(CLIENT_CHARACTERISTIC_CONFIG_UUID);
        if (cccd != null) {
            enqueueDescriptorWriteOnHandler(cccd, BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE);
        }
    }

    private void maybeSendArrivalOnHandler() {
        if (!started || !streamingStarted || !connected || arrivalSent) {
            return;
        }

        short activeMask = activeMaskProvider.getActiveGamepadMask(controllerNumber);
        int result = conn.sendControllerArrivalEvent(controllerNumber, activeMask, MoonBridge.LI_CTYPE_STEAM,
                0, MoonBridge.LI_CCAP_RAW_HID_REPORTS);
        if (result >= 0) {
            arrivalSent = true;
            LimeLog.info("Steam Controller raw HID bridge reported Steam Controller arrival to host");
        }
        else {
            LimeLog.warning("Steam Controller raw HID bridge failed to report arrival: " + result);
        }
    }

    private void onInputReportOnHandler(byte[] reportData) {
        if (reportData == null || reportData.length == 0) {
            return;
        }

        int length = Math.min(reportData.length, MoonBridge.LI_HID_MAX_REPORT_SIZE);
        maybeSendArrivalOnHandler();
        if (!arrivalSent) {
            return;
        }

        byte[] report = Arrays.copyOf(reportData, length);
        int result = conn.sendControllerRawHidReport(controllerNumber, MoonBridge.LI_HID_REPORT_TYPE_INPUT,
                report, (byte)length);
        if (result == MoonBridge.LI_ERR_UNSUPPORTED && !rawUnsupportedLogged) {
            rawUnsupportedLogged = true;
            LimeLog.warning("Host does not advertise controller raw HID reports");
        }
    }

    private void handleHostReportOnHandler(byte reportType, byte[] report) {
        if (!connected || currentGatt == null || report.length == 0) {
            return;
        }

        int reportId = report[0] & 0xFF;
        byte[] payload = Arrays.copyOfRange(report, 1, report.length);

        if (reportType == MoonBridge.LI_HID_REPORT_TYPE_OUTPUT) {
            BluetoothGattCharacteristic characteristic = outputCharacteristics.get(reportId);
            if (characteristic == null) {
                if (unknownOutputReportIds.add(reportId)) {
                    LimeLog.warning(String.format((Locale)null,
                            "Steam Controller raw HID bridge missing output characteristic for report 0x%02x", reportId));
                }
                return;
            }

            enqueueCharacteristicWriteOnHandler(characteristic, payload,
                    BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE);
        }
        else if (reportType == MoonBridge.LI_HID_REPORT_TYPE_FEATURE) {
            if (featureCharacteristic == null) {
                LimeLog.warning("Steam Controller raw HID bridge missing feature characteristic");
                return;
            }

            enqueueCharacteristicWriteOnHandler(featureCharacteristic, payload,
                    BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT);
        }
    }

    private void enqueueCharacteristicWriteOnHandler(BluetoothGattCharacteristic characteristic, byte[] value, int writeType) {
        pendingGattOperations.offer(GattOperation.characteristic(characteristic, value, writeType));
        drainGattOperationsOnHandler();
    }

    private void enqueueDescriptorWriteOnHandler(BluetoothGattDescriptor descriptor, byte[] value) {
        pendingGattOperations.offer(GattOperation.descriptor(descriptor, value));
        drainGattOperationsOnHandler();
    }

    private void drainGattOperationsOnHandler() {
        if (writeInFlight || currentGatt == null) {
            return;
        }

        GattOperation operation = pendingGattOperations.poll();
        if (operation == null) {
            return;
        }

        boolean success;
        if (operation.descriptor != null) {
            operation.descriptor.setValue(operation.value);
            writeInFlight = true;
            success = currentGatt.writeDescriptor(operation.descriptor);
        }
        else {
            operation.characteristic.setWriteType(operation.writeType);
            operation.characteristic.setValue(operation.value);
            writeInFlight = operation.writeType != BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE;
            success = currentGatt.writeCharacteristic(operation.characteristic);
        }

        if (!success || !writeInFlight) {
            writeInFlight = false;
            handler.post(new Runnable() {
                @Override
                public void run() {
                    drainGattOperationsOnHandler();
                }
            });
        }
    }

    private final ScanCallback scanCallback = new ScanCallback() {
        @Override
        public void onScanResult(int callbackType, final ScanResult result) {
            handler.post(new Runnable() {
                @Override
                public void run() {
                    if (started && currentGatt == null) {
                        connectDeviceOnHandler(result.getDevice());
                    }
                }
            });
        }

        @Override
        public void onScanFailed(final int errorCode) {
            handler.post(new Runnable() {
                @Override
                public void run() {
                    scanning = false;
                    LimeLog.warning("Steam Controller raw HID bridge scan failed: " + errorCode);
                }
            });
        }
    };

    private final BluetoothGattCallback gattCallback = new BluetoothGattCallback() {
        @Override
        public void onConnectionStateChange(final BluetoothGatt gatt, final int status, final int newState) {
            handler.post(new Runnable() {
                @Override
                public void run() {
                    if (status == BluetoothGatt.GATT_SUCCESS && newState == BluetoothProfile.STATE_CONNECTED) {
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP && gatt.requestMtu(517)) {
                            return;
                        }
                        discoverServicesOnHandler(gatt);
                    }
                    else if (status != BluetoothGatt.GATT_SUCCESS || newState == BluetoothProfile.STATE_DISCONNECTED) {
                        onDisconnectedOnHandler(gatt);
                    }
                }
            });
        }

        @Override
        public void onMtuChanged(final BluetoothGatt gatt, int mtu, int status) {
            handler.post(new Runnable() {
                @Override
                public void run() {
                    discoverServicesOnHandler(gatt);
                }
            });
        }

        @Override
        public void onServicesDiscovered(final BluetoothGatt gatt, int status) {
            handler.post(new Runnable() {
                @Override
                public void run() {
                    if (status == BluetoothGatt.GATT_SUCCESS) {
                        onServicesDiscoveredOnHandler(gatt);
                    }
                    else {
                        LimeLog.warning("Steam Controller raw HID bridge service discovery failed: " + status);
                        onDisconnectedOnHandler(gatt);
                    }
                }
            });
        }

        @Override
        public void onCharacteristicChanged(BluetoothGatt gatt, BluetoothGattCharacteristic characteristic) {
            final byte[] value = characteristic.getValue();
            handler.post(new Runnable() {
                @Override
                public void run() {
                    onInputReportOnHandler(value);
                }
            });
        }

        @Override
        @TargetApi(33)
        public void onCharacteristicChanged(BluetoothGatt gatt, BluetoothGattCharacteristic characteristic, final byte[] value) {
            handler.post(new Runnable() {
                @Override
                public void run() {
                    onInputReportOnHandler(value);
                }
            });
        }

        @Override
        public void onCharacteristicWrite(BluetoothGatt gatt, BluetoothGattCharacteristic characteristic, int status) {
            handler.post(new Runnable() {
                @Override
                public void run() {
                    writeInFlight = false;
                    drainGattOperationsOnHandler();
                }
            });
        }

        @Override
        public void onDescriptorWrite(BluetoothGatt gatt, BluetoothGattDescriptor descriptor, int status) {
            handler.post(new Runnable() {
                @Override
                public void run() {
                    writeInFlight = false;
                    drainGattOperationsOnHandler();
                }
            });
        }
    };

    private static class GattOperation {
        final BluetoothGattCharacteristic characteristic;
        final BluetoothGattDescriptor descriptor;
        final byte[] value;
        final int writeType;

        private GattOperation(BluetoothGattCharacteristic characteristic, BluetoothGattDescriptor descriptor,
                              byte[] value, int writeType) {
            this.characteristic = characteristic;
            this.descriptor = descriptor;
            this.value = value;
            this.writeType = writeType;
        }

        static GattOperation characteristic(BluetoothGattCharacteristic characteristic, byte[] value, int writeType) {
            return new GattOperation(characteristic, null, value, writeType);
        }

        static GattOperation descriptor(BluetoothGattDescriptor descriptor, byte[] value) {
            return new GattOperation(null, descriptor, value, 0);
        }
    }
}
