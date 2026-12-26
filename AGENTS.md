# AGENTS.md

This file provides guidance to coding agents when working with code in this repository.

EcmDroid: Android app (Java, single `:app` module) to diagnose and configure Buell motorcycles with a DDFI, DDFI-2 or DDFI-3 ECM over Bluetooth, BLE, USB-serial or TCP.

## Commands

```bash
./gradlew assembleDebug                 # build debug APK
./gradlew installDebug                  # install on connected device
./gradlew assembleRelease               # signed only if keystore.properties exists
./gradlew lintDebug                     # fails on existing errors (mainly Range, MissingPermission); compare before/after
./gradlew assembleDebugAndroidTest      # compile the tests without a device

# All tests are instrumented (app/src/androidTest): device or emulator required.
# There are no JVM unit tests; `./gradlew test` verifies nothing.
./gradlew connectedDebugAndroidTest
./gradlew connectedDebugAndroidTest -Pandroid.testInstrumentationRunnerArguments.class=org.ecmdroid.TestPDU
./gradlew connectedDebugAndroidTest -Pandroid.testInstrumentationRunnerArguments.class=org.ecmdroid.TestPDU#testGetRequest
```

Dependency versions live in `gradle/libs.versions.toml`; `versionCode`/`versionName` in `app/build.gradle.kts`. User-visible changes are listed per release in `CHANGES`.

To run the app without a real ECM, use [ecmsim](https://github.com/ecmdroid/ecmsim), a TCP simulator (port 6275): set the app's connection type to TCP/IP and point it at the simulator host. A local checkout may exist in `ecmsim/`; it is a separate git repo, not part of this one.

## Architecture

**`ECM` (singleton) is the hub.** It owns the connection, the current `EEPROM` and the latest runtime data (`rtData`). Each `connect(...)` overload reduces its transport to an `InputStream`/`OutputStream` pair (BLE and USB callbacks are bridged through piped streams), so everything above works the same on all transports. `sendPDU()` is synchronized: one request, one response.

**`PDU`** does framing and checksums. The ECM address is static state set by `PDU.setProtocol()`: stock/P&A ECMs use 0x42 at 9600 baud, Factory Race ECMs 0x55 at 19200 baud. The app sets the baud rate only for USB; Bluetooth adapters must be preconfigured.

**ECM knowledge lives in a bundled SQLite DB, not in code.** The 5-character ECM ID (e.g. `BUEIB`, the prefix of the version string) selects a row in `eeprom`, whose `category` joins to:
- `pages`: EEPROM page layout
- `eeoffsets` / `rtoffsets`: variable offsets, scaling and types for EEPROM / runtime data
- `names`, `bits`: labels, units, formats, bit meanings and trouble codes (no category; joined by `varname`)

`VariableProvider` and `BitSetProvider` turn these rows into cached `Variable`, `BitSet` and `Bit` objects, which decode and encode values in the raw byte arrays. `getRtVariable()` looks up by `names.origname`, `getEEPROMVariable()` by `names.varname`. `getBitSet()` always uses `varname`, for runtime data too (e.g. `HDiag0_LD`, not its origname `HDiag0`). A variable or bit set absent for an ECM yields null, so callers must handle that.

**EEPROM page zero is special.** Its variables have *negative* offsets, resolved from the end of the buffer. It is stored last in the buffer, read one byte at a time, and addressed so that it ends at 0xFF on the ECM. Only variables listed in `ECM.PAGE_ZERO_VARS_TO_WRITE` are ever written to it. EEPROM files may lack it (`size` vs. `xsize` in the DB; check `hasPageZero()`).

**Editing and burning.** `setEEPROMValue()`/`setEEPROMBits()` change only the in-memory buffer and mark pages as touched. `BurnTask` writes to the ECM after checking that the EEPROM ID matches the connected ECM; it writes all pages unless fast burning is enabled. Mistakes here can write bad data to a real ECM.

**Setup screen is data-driven.** Preference keys in `res/xml/ecm_setup.xml` are EEPROM variable names, or bits as `Name[bit,bit]`; `:` separates alternatives, the first one present on the ECM winning. `SetupFragment` binds them, so adding a setting often needs only XML. Exception: page-zero settings (negative offset) must also be listed in `ECM.PAGE_ZERO_VARS_TO_WRITE`; otherwise the edit is silently skipped while the burn still reports success.

**Live data and logging.** `EcmDroidService` polls runtime data on its own thread and sends a `REALTIME_DATA` broadcast; UI then reads values from `ECM`. Log format: 5-byte ECM ID, then per record a 4-byte timestamp (1/100 s) plus the raw response PDU. `Bin2MslConverter` converts logs to MegaLogViewer format using its own per-ECM record lengths and the `runtime*.tab` resources, *not* the DB, so runtime layout changes must be made in both.

**UI.** `MainActivity` hosts the screens as framework `android.app.Fragment`s and `android.preference` classes, not their AndroidX versions. `TorqueValuesFragment` is actually an Activity. ECM I/O runs in `ProgressDialogTask` (AsyncTask) subclasses, which return an `Exception` on failure and null on success.

`de.kai_morich.simple_bluetooth_le_terminal` is adapted third-party BLE code.

## Updating the ECM database

`README.db` describes converting an ecmspy.com MySQL dump. The DB is committed as `app/src/main/assets/ecmdroid.db.gz` (`README.db` still says `assets/`). The build decompresses it, so code opens `ecmdroid.db`. Always increase `DB_VERSION` in `DBHelper`, or existing installs keep the old DB.

To inspect it:

```bash
zcat app/src/main/assets/ecmdroid.db.gz > /tmp/ecmdroid.db && sqlite3 /tmp/ecmdroid.db .schema
```

## Git commits
- Only commit if the user asks for it
- Focus on *why*, not what in the commit message
- Follow the 50/72 rule for commit messages
- Every commit message must end with a trailer crediting the coding agent and the model.
  Example: `Co-Authored-By: pi.dev v1.11.0 + Qwen4-35B-A3B`
