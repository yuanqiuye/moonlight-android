# Apollo Steam Controller raw HID forwarding plan

## Goal

Make Moonlight Android capable of forwarding a Bluetooth-connected 2026 Steam Controller to the custom Apollo host using the same Apollo raw HID extension already used by VoidLink.

The target behavior is transport-level parity with the existing VoidLink path, not normalized Xbox input. Android may still expose the controller as a regular `InputDevice`, but the raw Steam Controller path must advertise the controller as `LI_CTYPE_STEAM` with `LI_CCAP_RAW_HID_REPORTS` and forward HID reports through the Apollo raw HID packet contract.

## Current upstream gaps

Upstream Moonlight Android has the standard Sunshine controller extensions for arrival, touch, motion, battery, rumble triggers, and RGB LED. It does not have the Apollo raw HID extension:

- `moonlight-common-c` does not define `SS_CONTROLLER_RAW_HID_MAGIC` or `LiSendControllerRawHidReport()`.
- The encrypted control stream does not recognize Apollo's host-to-client raw HID packet type `0x5505`.
- The JNI bridge exposes no raw HID send function and no host feedback callback.
- `ControllerHandler` only sends normalized controller state from Android `InputDevice`/USB paths.
- The manifest has no Bluetooth LE permissions needed to connect to the Steam Controller's Valve GATT service.

## Wire contract to match

The Apollo extension uses:

- client-to-host input packet magic: `SS_CONTROLLER_RAW_HID_MAGIC = 0x55000009`
- max report size: 64 bytes
- report types: input `0x01`, output `0x02`, feature `0x03`
- host-to-client encrypted control packet type: `0x5505`
- controller type: `LI_CTYPE_STEAM = 0x04`
- controller capability: `LI_CCAP_RAW_HID_REPORTS = 0x100`
- host feature flag: `LI_FF_CONTROLLER_RAW_HID_REPORTS = 0x04`

For 2026 Steam Controller / Triton direct Bluetooth parity:

- BLE Valve service: `100F6C32-1735-4313-B402-38567131E5F3`
- D0G input characteristic: `100F6C33-1735-4313-B402-38567131E5F3`
- feature/report characteristic: `100F6C34-1735-4313-B402-38567131E5F3`
- Triton input characteristic: `100F6C7A-1735-4313-B402-38567131E5F3`
- Triton output characteristics map by `reportId = uuidSuffix - 0x35`; valid output report IDs are `>= 0x80`
- Android must forward input notifications as the full report bytes it receives.
- Host output reports must route by first byte as the report ID, strip only that first report ID byte, and write the remaining payload to the mapped output characteristic with write-without-response.
- Host feature reports must strip only the first report ID byte and write the remaining payload to `100F6C34` with write-with-response.

## Implementation stages

1. Patch `moonlight-common-c` in this Android repo with the Apollo raw HID protocol extension:
   - `Input.h`: add raw HID packet structure and constants.
   - `InputStream.c`: add raw HID packet holder union member and `LiSendControllerRawHidReport()`.
   - `ControlStream.c`: add host-to-client packet index `0x5505`, queue parsing, and async callback dispatch.
   - `Limelight.h`: add controller type/capability/feature constants, callback typedef, and function declaration.
   - Keep SDP feature negotiation aligned with Apollo's existing common-c copy; the raw HID path uses the host feature flag plus controller arrival capability, not a new `x-ml-general.featureFlags` bit.
   - `FakeCallbacks.c`: keep callback fixups safe for clients that do not implement raw HID.

2. Patch the Android JNI bridge:
   - `MoonBridge.java`: expose raw HID constants, native send function, and Java callback.
   - `callbacks.c`: bridge Apollo host feedback from `ConnListenerControllerRawHidReport` into Java.
   - `simplejni.c`: bridge Java `sendControllerRawHidReport()` into `LiSendControllerRawHidReport()`.
   - `NvConnection`/`NvConnectionListener`: add typed wrappers so Java input code does not call JNI directly.

3. Add an Android BLE bridge for the Steam Controller:
   - scan for or connect to Valve's BLE service.
   - discover input/output/feature characteristics.
   - enable notifications on the D0G and Triton input characteristics.
   - send controller arrival with `LI_CTYPE_STEAM` and `LI_CCAP_RAW_HID_REPORTS`.
   - forward BLE input notifications to Apollo raw HID input packets.
   - write host raw output/feature reports back to the matching BLE characteristics using the VoidLink routing rules.

4. Integrate lifecycle with `ControllerHandler`/`Game`:
   - start the BLE bridge for active streams.
   - stop it when the stream stops.
   - forward host raw HID callbacks from `Game` to `ControllerHandler` to the bridge.
   - suppress normalized Android `InputDevice` handling for Valve Steam Controller devices while the raw path is active to avoid duplicate Xbox-normalized input.

5. Add manifest permissions:
   - Android 12+: `BLUETOOTH_SCAN`, `BLUETOOTH_CONNECT`
   - legacy: `BLUETOOTH`, `BLUETOOTH_ADMIN`, `ACCESS_FINE_LOCATION` with `maxSdkVersion=30`
   - declare BLE as non-required so non-BLE devices can still install the app.

## Validation

Static validation should confirm:

- no JNI signature mismatch for raw HID callback/send methods
- `SS_CONTROLLER_RAW_HID_MAGIC` packet size stays within the input packet holder limit
- Apollo host feature flag handling exposes raw HID support to the client before reports are sent
- Java compile has all Android BLE permission checks gated by SDK level

Runtime validation still needs a real Android device:

- pair the app with custom Apollo
- connect a 2026 Steam Controller over Bluetooth to Android
- confirm Apollo creates a Steam Controller via WinUHid, not a normalized Xbox controller
- confirm Steam runtime device identify and touchpad haptics match direct Bluetooth behavior as closely as the Android BLE stack allows
