/*
 EcmDroid - Android Diagnostic Tool for Buell Motorcycles
 Copyright (C) 2012 by Michel Marti

 This program is free software; you can redistribute it and/or
 modify it under the terms of the GNU General Public License
 as published by the Free Software Foundation; either version 3
 of the License, or (at your option) any later version.

 This program is distributed in the hope that it will be useful,
 but WITHOUT ANY WARRANTY; without even the implied warranty of
 MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 GNU General Public License for more details.

 You should have received a copy of the GNU General Public License
 along with this program; if not, see <http://www.gnu.org/licenses/>.
 */
package org.ecmdroid;

import android.annotation.SuppressLint;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothSocket;
import android.content.Context;
import android.text.format.DateFormat;
import android.util.Log;

import com.hoho.android.usbserial.driver.UsbSerialPort;
import com.hoho.android.usbserial.util.SerialInputOutputManager;

import org.ecmdroid.Constants.DataSource;
import org.ecmdroid.Constants.Variables;
import org.ecmdroid.EEPROM.Page;
import org.ecmdroid.Error.ErrorType;
import org.ecmdroid.PDU.Function;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.PipedInputStream;
import java.io.PipedOutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.text.ParseException;
import java.util.Calendar;
import java.util.Collection;
import java.util.LinkedList;
import java.util.List;
import java.util.UUID;

import de.kai_morich.simple_bluetooth_le_terminal.SerialListener;
import de.kai_morich.simple_bluetooth_le_terminal.SerialSocket;

/**
 * This class represents the main interface to your Buell ECM. Communication
 * with the ECM may take place via a Bluetooth SPP adapter or TCP/IP. Functions
 * include:
 * <ul>
 * <li>Reading stored errors</li>
 * <li>Executing "Active" Tests (e.g. run the fuel pump)</li>
 * <li>reading runtime ("live") data</li>
 * <li>reading and writing EEPROM data (e.g. ECM settings)</li>
 * </ul>
 * <p>
 * When using a bluetooth adapter, the Initial pairing of your android device
 * and the adapter must be done using the Android Settings application (Wireless
 * & Network). Also, make sure that the adapter is set to 9600, 8N1, No
 * Handshake.
 * </p>
 * <p>
 * Use {@link ECM#getInstance(Context)} as a starting point and call one of the
 * connect() methods for establishing a connection to the ECM. Before EEPROM
 * data can be accessed, you must call {@link ECM#setupEEPROM()}.
 * </p>
 */
public class ECM {

	/**
	 * ECM Type. DDFI-1 (Tubers), DDFI-2 (XBs -2007), DDFI-3 (XB 2008-, 1125R/CR)
	 */
	public enum Type {
		DDFI1, DDFI2, DDFI3;

		public static Type getType(String type) {
			if ("DDFI".equals(type)) return DDFI1;
			if ("DDFI-2".equals(type)) return DDFI2;
			if ("DDFI-3".equals(type)) return DDFI3;
			return null;
		}
	}

	/**
	 * Supported ECM protocols (stock or factory-race).
	 */
	public enum Protocol {
		STOCK("Stock / P&A"), FACTORY_RACE("Factory Race");

		private String label;

		Protocol(String label) {
			this.label = label;
		}

		@Override
		public String toString() {
			return label;
		}
	}

	private static final boolean D = false;
	private VariableProvider variableProvider;
	private BitSetProvider bitsetProvider;

	private static final int DEFAULT_TIMEOUT = 1000;
	// Runtime-data polling: a full answer takes ~150-250 ms, so a lost answer is detected sooner
	// (a failed poll then costs ~0.4 s instead of ~1.3 s). Only used by readRTData().
	private static final int RT_TIMEOUT = 400;
	private static final int TCP_CONNECT_TIMEOUT = 5000;
	private static final String TAG = "ECM";
	private static final UUID uuid = UUID.fromString("00001101-0000-1000-8000-00805F9B34FB");
	private static final String UNKNOWN = "N/A";
	private static final int PAGE_ZERO_OFFSET = 0xFF; // Page 0 always starts at 0xFF

	// List of EEPROM values that will be written to page 0
	private static final String[] PAGE_ZERO_VARS_TO_WRITE = new String[]{
			Variables.LFuel1,
			Variables.KBaro
	};

	@SuppressLint("StaticFieldLeak")
	private static ECM singleton;

	private byte[] mReceiveBuffer = new byte[256];
	private SerialInputOutputManager usbIoManager;
	private boolean connected;
	private Object socket;
	private InputStream in;
	private OutputStream out;
	private EEPROM eeprom;
	private byte[] rtData;
	private boolean recording;
	private Context context;
	private Protocol protocol = Protocol.STOCK;

	private ECM(Context ctx) {
		variableProvider = VariableProvider.getInstance(ctx);
		bitsetProvider = BitSetProvider.getInstance(ctx);
		context = ctx;
	}

	/**
	 * Connect to given Bluetooth Classic Serial Port Profile (SPP)
	 *
	 * @param bluetoothDevice the bluetooth modem
	 * @throws IOException
	 */
	public void connect(BluetoothDevice bluetoothDevice, Protocol protocol) throws IOException {
		BluetoothSocket s = null;
		try {
			s = bluetoothDevice.createRfcommSocketToServiceRecord(uuid);

			if (s != null) {
				s.connect();
				if (D) Log.d(TAG, "Max receive: " + s.getMaxReceivePacketSize() +", max transmit: " + s.getMaxTransmitPacketSize());
				in = s.getInputStream();
				out = s.getOutputStream();
				socket = s;
			}
		} catch (IOException e) {
			Log.w(TAG, "Unable to connect. ", e);
			if (socket != null) {
				try {
					if (s != null) s.close();
				} catch (IOException e1) {
				}
				socket = null;
			}
			throw e;
		}
		this.protocol = protocol;
		PDU.setProtocol(protocol);
		connected = true;
	}

	public void connect(UsbSerialPort uart, Protocol protocol) throws IOException {
		try {

			final PipedOutputStream uartOutPipe = new PipedOutputStream();
			this.in = new PipedInputStream(uartOutPipe);
			usbIoManager = new SerialInputOutputManager(uart, new SerialInputOutputManager.Listener() {
				/**
				 * SerialInputOutputManager Listener functions
				 */
				@Override
				public void onNewData(byte[] data) {
					try {
						uartOutPipe.write(data);
					} catch (IOException e) {
						Log.e(TAG, "IO Exception while trying to write to UART", e);
						throw new RuntimeException(e);
					}
				}

				@Override
				public void onRunError(Exception e) {
					Log.e(TAG, "UART read/write run error", e);
				}
			});
			this.out = new OutputStream() {
				@Override
				public void write(int i) throws IOException {
					write(new byte[]{(byte) i});
				}

				@Override
				public void write(byte[] b) throws IOException {
					uart.write(b, 2000);
				}
			};
			usbIoManager.start();
		} catch (Exception e) {
			Log.w(TAG, "Unable to connect to USB UART", e);
			throw e;
		}
		this.protocol = protocol;
		PDU.setProtocol(protocol);
		connected = true;
	}
	/**
	 * Connect to BLE device
	 */
	public void connect(Context ctx, BluetoothDevice device, Protocol protocol) throws IOException {
		final SerialSocket s = new SerialSocket(ctx, device);
		final Object monitor = new Object();
		final PipedOutputStream out = new PipedOutputStream();
		PipedInputStream in = new PipedInputStream(out);
		connected = false;

		s.connect(new SerialListener() {
			@Override
			public void onSerialConnect() {
				Log.i(TAG, "BLE connected!");
				connected = true;
				synchronized (monitor) {
					monitor.notify();
				}
			}

			@Override
			public void onSerialConnectError(Exception e) {
				Log.e(TAG, "BLE connect error!", e);
				synchronized (monitor) {
					monitor.notify();
				}
			}

			@Override
			public void onSerialRead(byte[] data) {
				// Log.d(TAG, "On Serial Read: " + Utils.hexdump(data));
				try {
					out.write(data);
				} catch (IOException e) {
					Log.e(TAG, "out.write failed");
				}
			}

			@Override
			public void onSerialIoError(Exception e) {
				Log.e(TAG, "On Serial IO Error", e);
				try {
					out.close();
				} catch (IOException ioe) {
					Log.w(TAG, "Error closing BLE pipe", ioe);
				}
				handleConnectionLost(e);
			}
		});
		synchronized (monitor) {
			try {
				if (D) Log.d(TAG, "Waiting for BLE connection...");
				monitor.wait();
			} catch (InterruptedException e) {
				if (D) Log.d(TAG, "Interrupted");
			}
		}
		if (!connected) {
			throw new IOException("BLE connection failed");
		}

		this.protocol = protocol;
		PDU.setProtocol(this.protocol);
		this.in = in;
		this.out = new OutputStream() {
			@Override
			public void write(int i) throws IOException {
				s.write(new byte[]{(byte) i});
			}

			@Override
			public void write(byte[] b) throws IOException {
				s.write(b);
			}
		};
		this.socket = s;
	}
	/**
	 * Connect via TCP
	 *
	 * @param host host name
	 * @param port port
	 */
	public void connect(String host, int port, Protocol protocol) throws IOException {
		Socket s = new Socket();
		s.connect(new InetSocketAddress(host, port), TCP_CONNECT_TIMEOUT);
		in = s.getInputStream();
		out = s.getOutputStream();
		socket = s;
		this.protocol = protocol;
		PDU.setProtocol(protocol);
		connected = true;
	}


	/**
	 * Disconnect from the ECM
	 *
	 * @throws IOException
	 */
	public synchronized void disconnect() throws IOException {
		if (connected) {
			try {
				if (socket != null) {
					try {
						if (socket instanceof BluetoothSocket) {
							((BluetoothSocket) socket).close();
						} else if (socket instanceof Socket) {
							((Socket) socket).close();
						} else if (socket instanceof SerialSocket) {
							((SerialSocket) socket).disconnect();
						}
					} finally {
						socket = null;
					}
				} else {
					// USB uart
					try {
						if (usbIoManager != null) {
							usbIoManager.stop();
						}
					} finally {
						usbIoManager = null;
					}
				}
			} finally {
				this.in = null;
				this.out = null;
				connected = false;
				rtData = null;
			}
		}
	}

	/**
	 * Marks the connection as lost and releases any underlying transport
	 * resources. Invoked internally when I/O to the ECM fails unexpectedly
	 * (e.g. the Bluetooth link is dropped or goes out of range), as opposed
	 * to a user-initiated {@link #disconnect()}.
	 */
	private synchronized void handleConnectionLost(Exception cause) {
		if (!connected) {
			return;
		}
		Log.w(TAG, "Connection to ECM lost: " + cause, cause);
		try {
			disconnect();
		} catch (IOException ioe) {
			Log.w(TAG, "Error releasing broken connection", ioe);
		}
	}

	/**
	 * Send a protocol data unit (PDU) to the ECM and return the ECMs response
	 */
	synchronized PDU sendPDU(PDU pdu) throws IOException {
		// The protocol is strict request/response with no unsolicited messages, so
		// anything already in the input buffer before sending is a stale leftover
		// (e.g. a late answer to a timed-out request) and must not be read as the
		// answer to this request.
		return sendPDU(pdu, DEFAULT_TIMEOUT, true);
	}

	/**
	 * @param timeout    read timeout (ms) for the header and for the body of the answer
	 * @param drainFirst discard stale bytes (e.g. a late answer to a timed-out request) before sending
	 */
	synchronized PDU sendPDU(PDU pdu, int timeout, boolean drainFirst) throws IOException {
		try {
			if (D) Log.d(TAG, "Sending: " + pdu);
			if (out == null) {
				throw new IOException("OutputStream to RFCOMM not available.");
			}
			byte[] bytes = pdu.getBytes();
			if (drainFirst) {
				drainInput();
			}
			out.write(bytes);
			// Wait for response
			PDU ret = receivePDU(timeout);
			if (!ret.isResponse()) {
				throw new IOException("No valid response from ECM (wrong Protocol?)");
			}
			if (!ret.isACK()) {
				throw new IOException("Request not acknowledged by ECM (error code " + ret.getErrorIndicator() + ").");
			}
			return ret;
		} catch (IOException ioe) {
			Log.e(TAG, "IO Exception sending PDU", ioe);
			handleConnectionLost(ioe);
			throw ioe;
		} catch (RuntimeException rte) {
			Log.e(TAG, "Runtime Exception sending PDU", rte);
			throw rte;
		}
	}

	public PDU receivePDU() throws IOException {
		return receivePDU(DEFAULT_TIMEOUT);
	}

	private void drainInput() {
		try {
			while (in != null && in.available() > 0) {
				in.read();
			}
		} catch (IOException e) {
			// ignore, the next read will report real problems
		}
	}

	/**
	 * Reads a PDU header, resynchronising on the next valid one. Bytes left over
	 * from a late answer to a timed-out request are skipped instead of being
	 * mistaken for a header (which used to cost a whole extra timeout while the
	 * bogus length byte was waited on). A valid header is SOH, sender = ECM,
	 * recipient = us, length, EOH, SOT.
	 */
	private void readHeader(int timeout) throws IOException {
		if (in == null) {
			throw new IOException("InputStream to ECM not available.");
		}
		byte[] window = new byte[6];
		int filled = 0;
		long deadline = System.nanoTime() + timeout * 1000000L;
		while (System.nanoTime() < deadline) {
			if (in.available() > 0) {
				int b = in.read();
				if (b == -1) {
					throw new IOException("EOF while reading PDU header.");
				}
				if (filled < window.length) {
					window[filled++] = (byte) b;
				} else {
					System.arraycopy(window, 1, window, 0, window.length - 1);
					window[window.length - 1] = (byte) b;
				}
				if (filled == window.length
						&& window[0] == PDU.SOH
						&& window[1] == PDU.getECMID()
						&& window[2] == PDU.DROID_ID
						&& window[4] == PDU.EOH
						&& window[5] == PDU.SOT) {
					System.arraycopy(window, 0, mReceiveBuffer, 0, window.length);
					return;
				}
			} else {
				try {
					Thread.sleep(10);
				} catch (InterruptedException e) {
					Thread.currentThread().interrupt();
					throw new IOException("Interrupted while reading PDU header.");
				}
			}
		}
		throw new IOException("Timeout reading PDU header.");
	}

	public PDU receivePDU(int timeout) throws IOException {
		try {
			readHeader(timeout);
			int len = mReceiveBuffer[3] & 0xff;
			if (len > mReceiveBuffer.length - 7) {
				throw new IOException("Invalid PDU length received: " + len);
			}
			// Log.d(TAG, "Start of PDU: " + Utils.hexdump(mReceiveBuffer, 0, 6));
			read(mReceiveBuffer, 6, len + 1, timeout);
			PDU response;
			try {
				response = new PDU(mReceiveBuffer, len + 7);
			} catch (ParseException e) {
				throw new IOException("Unable to parse incoming PDU. " + e.getLocalizedMessage());
			}
			if (D) Log.d(TAG, "Received: " + response);
			return response;
		} catch (IOException ioe) {
			Log.e(TAG, "I/O Exception receiving PDU. " + ioe.getMessage());
			// Drain receive buffer, we might be out-of-sync
			try {
				while (in.available() > 0) {
					in.read();
				}
			} catch (IOException e) {
			}
			throw ioe;
		}
	}

	/**
	 * Read out and return the version of the currently connected ECM. You must invoke
	 * this method before EEPROM data can be accessed.
	 *
	 * @return the full ECM version string (e.g. "BUEIB310 12-11-03")
	 * @throws IOException if communicating with the ECM fails
	 */
	public String setupEEPROM() throws IOException {
		String ret = readVersion();
		Log.i(TAG, "ECM Version: " + ret);
		eeprom = EEPROM.get(ret, context);
		if (eeprom != null) {
			eeprom.setVersion(ret);
		} else {
			Log.w(TAG, "Unknown ECM ID " + ret);
			throw new IOException("Unsupported ECM Version '" + ret + "'!");
		}
		return ret;
	}

	/**
	 * Returns the currently active protocol (STOCK or FACTORY_RACE)
	 */
	public Protocol getCurrentProtocol() {
		return protocol;
	}

	/**
	 * Return the current ECM version string
	 */
	public String getVersion() {
		return eeprom == null ? null : eeprom.getVersion();
	}

	/**
	 * Request the version string from the ECM
	 */
	public String readVersion() throws IOException {
		PDU response = sendPDU(PDU.getVersion());
		return new String(response.getEEPromData(), "US-ASCII");
	}

	/**
	 * Returns the current state of the ECM (Busy/Idle)
	 *
	 * @return 0 if the ECM is idle, any other value if it's busy.
	 * @throws IOException if communicating with the ECM fails
	 */
	public byte getCurrentState() throws IOException {
		PDU response = sendPDU(PDU.getCurrentState());
		return response.getEEPromData()[0];
	}

	/**
	 * Check if the ECM is busy.
	 *
	 * @return true if it is busy, otherwise false.
	 * @throws IOException if communicating with the ECM fails
	 */
	public boolean isBusy() throws IOException {
		return getCurrentState() != 0;
	}

	/**
	 * Run a test function
	 *
	 * @param function the function to invoke
	 * @throws IOException if an I/O error occurred
	 */
	public void runTest(Function function) throws IOException {
		PDU response = sendPDU(PDU.commandRequest(function));
		if (!response.isACK()) {
			throw new IOException("Test failed.");
		}
	}

	/**
	 * Read a single page from the EEPROM. The data read will be stored within the byte array
	 * of the EEPROM object holding the page.
	 *
	 * @param page the Page to read
	 * @throws IOException if an I/O error occurred
	 */
	public void readEEPromPage(Page page) throws IOException {
		byte[] buffer = page.getParent().getBytes();
		for (int i = 0; i < page.length(); ) {
			int dtr = Math.min(page.length() - i, 16);
			int offset = i;
			if (page.nr() == 0) { // Page zero is special
				offset = PAGE_ZERO_OFFSET - page.length() + i + 1;
				dtr = 1;
			}
			if (D)
				Log.d(TAG, "Reading " + dtr + " bytes from page " + page.nr() + " at offset " + offset + " to local buffer at offset " + (page.start() + i));
			PDU response = sendPDU(PDU.getRequest(page.nr(), offset, dtr));
			if (response.getEEPromData().length != dtr) {
				throw new IOException("Requested " + dtr + " bytes from ECM but received " + response.getEEPromData().length);
			}
			System.arraycopy(response.getEEPromData(), 0, buffer, page.start() + i, dtr);
			i += dtr;
		}
	}

	/**
	 * Write a single page to the EEPROM
	 *
	 * @param page the page to write
	 * @throws IOException if an I/O error occurs during programming
	 */
	public void writeEEPromPage(Page page) throws IOException {
		if (page.nr() == 0) { // Selectively write page zero
			byte[] buffer = page.getBytes(0, page.length(), new byte[page.length()], 0);
			for (String varName : PAGE_ZERO_VARS_TO_WRITE) {
				Variable var = this.getEEPROMValue(varName);
				if (var != null) {
					Log.d(TAG, "Writing page 0 " + varName);
					sendPDU(PDU.setRequest(page.nr(), PAGE_ZERO_OFFSET + var.getOffset() + 1, buffer, buffer.length + var.getOffset(), var.getSize()));
				}
			}
		} else {
			byte[] buffer = page.getParent().getBytes();
			for (int i = 0; i < page.length(); ) {
				int dtr = Math.min(page.length() - i, 16);
				int offset = i;
				sendPDU(PDU.setRequest(page.nr(), offset, buffer, page.start() + offset, dtr));
				i += dtr;
			}
		}
		page.saved();
	}


	/**
	 * Request runtime data from the ECM
	 *
	 * @return a byte[] holding the Runtime Data (payload only)
	 * @throws IOException if an I/O error occurred.
	 */
	public byte[] readRTData() throws IOException {
		PDU response = sendPDU(PDU.getRuntimeData(), RT_TIMEOUT, true);
		rtData = response.getBytes();
		return rtData;
	}

	private int read(byte[] buffer, int offset, int len, int timeout) throws IOException {
		// Log.d(TAG, "Trying to read " + len + " bytes to buffer at offset " + offset + "(timeout: " + timeout + ")");
		if (offset + len >= buffer.length) {
			throw new IOException(offset + len + ": Array index out of bounds.");
		}
		int r = 0;
		while (r < len && timeout > 0) {
			if (in.available() > 0) {
				do {
					int toRead = Math.min(len - r, in.available());
					try {
						int i = in.read(buffer, r + offset, toRead);
						if (i == -1) {
							throw new IOException("EOF while reading " + toRead + "/" + len + " bytes at offset " + (r + offset));
						}
						r += i;
					} catch (RuntimeException rte) {
						throw new IOException("Runtime Exception while reading " + toRead + " bytes at offset " + (r + offset));
					}
				} while (r < len && in.available() > 0);
			} else {
				try {
					Thread.sleep(10);
					timeout -= 10;
				} catch (InterruptedException e) {
				}
			}
		}
		// Log.d(TAG, "Bytes read in total: " + r + ", " + Utils.hexdump(buffer, 0, r));
		if (r != len) {
			throw new IOException("Timeout reading " + r + " from " + len + " bytes.");
		}
		return r;
	}

	/**
	 * Returns the single {@code ECM} instance.
	 *
	 * @param ctx the Android Context
	 */
	public static synchronized ECM getInstance(Context ctx) {
		if (singleton == null) {
			singleton = new ECM(ctx);
		}
		return singleton;
	}

	/**
	 * Indicates if a connection to the underlying ECM is established.
	 */
	public boolean isConnected() {
		return connected;
	}

	/**
	 * Returns a reference to the ECMs EEPROM contents.
	 *
	 * @return the EEPROM or null if you have not yet called
	 * {@link #setupEEPROM()} after establishing a connection.
	 */
	public EEPROM getEEPROM() {
		return eeprom;
	}

	/**
	 * Retrieve all current or historic (stored) error codes.
	 *
	 * @param type the type of error
	 * @return a (possibly empty) list of errors or null
	 * @throws IOException if an I/O error occurs
	 */
	public Collection<Error> getErrors(ErrorType type) throws IOException {
		String field = (type == ErrorType.CURRENT ? "CDiag%d" : "HDiag%d_LD");
		DataSource ds = DataSource.RUNTIME_DATA;
		if (getRuntimeData() == null && isConnected()) {
			readRTData();
		}

		byte[] data = getRuntimeData();
		if (data == null) {
			if (type == ErrorType.STORED && eeprom != null && eeprom.isEepromRead()) {
				if (D) Log.d(TAG, "No live data, falling back to EEPROM data for stored errors...");
				data = eeprom.getBytes();
				field = "HDiag%d";
				ds = DataSource.EEPROM;
			} else {
				return null;
			}
		}

		List<Error> errors = new LinkedList<Error>();
		if (data != null) {
			for (int i = 0; ; i++) {
				String f = String.format(field, i);
				BitSet bitset = bitsetProvider.getBitSet(this.eeprom.getId(), f, ds);
				if (bitset == null) {
					break;
				}
				if (ds == DataSource.EEPROM && bitset.getOffset() < 0 && !eeprom.hasPageZero()) {
					if (D)
						Log.d(TAG, f + ": Skipping troublecode variable at offset " + bitset.getOffset());
					continue;
				}
				if (D)
					Log.d(TAG, "Checking field " + f + "(offset " + bitset.getOffset() + ") for errors");
				for (Bit bit : bitset) {
					if (bit.refreshValue(data)) {
						Error e = new Error();
						e.setCode(bit.getCode());
						e.setType(type);
						e.setDescription(bit.getRemark());
						if (D) Log.d(TAG, "Error read: " + e);
						errors.add(e);
					}
				}
			}
		}
		return errors;
	}


	public void setRuntimeData(byte[] data) {
		rtData = data;
	}

	public byte[] getRuntimeData() {
		return rtData;
	}

	public Variable getRuntimeValue(String name) {
		if (this.eeprom == null) return null;
		Variable v = variableProvider.getRtVariable(getId(), name);
		if (v != null) {
			byte[] tmp = rtData;
			if (tmp != null) {
				v.refreshValue(tmp);
			}
		}
		return v;
	}

	public String getFormattedEEPROMValue(String name, String default_value) {
		Variable var = getEEPROMValue(name);
		if (var == null) {
			return default_value;
		}
		String ret = var.getFormattedValue();
		if (Utils.isEmptyString(ret)) {
			ret = default_value;
		}
		return ret;
	}

	public Variable getEEPROMValue(String name) {
		if (name == null || eeprom == null) {
			return null;
		}

		Variable var = this.variableProvider.getEEPROMVariable(getId(), name);
		if (var != null) {
			if (var.getOffset() < 0 && !eeprom.hasPageZero()) {
				return null;
			}
			var.refreshValue(eeprom.getBytes());
		}
		return var;
	}

	/**
	 * Get EEPROM Variable definition at given offset or just in front of it.
	 *
	 * @param offset the offset
	 * @return a Variable or null if not found
	 */
	public Variable getEEPROMValueNearOffset(int offset) {
		return variableProvider.getNearestEEPROMVariable(getId(), offset);
	}


	public Bit getEEPROMBit(String name, int bit) {
		BitSet bitset = bitsetProvider.getBitSet(getId(), name, DataSource.EEPROM);
		if (bitset != null) {
			Bit b = bitset.getBit(bit);
			if (b.getOffset() < 0 && !eeprom.hasPageZero()) {
				return null;
			}
			b.refreshValue(eeprom.getBytes());
			return b;
		}
		return null;
	}

	public Type getType() {
		return eeprom == null ? null : eeprom.getType();
	}

	public void setEEPROM(EEPROM eeprom) {
		this.eeprom = eeprom;
	}

	public String getId() {
		return eeprom == null ? null : eeprom.getId();
	}

	public void setRecording(boolean recording) {
		this.recording = recording;
	}

	public boolean isRecording() {
		return recording;
	}

	public String getSerialNo() {
		return getFormattedEEPROMValue(Variables.KMFG_Serial, UNKNOWN);
	}

	public String getMfgDate() {
		String year = getFormattedEEPROMValue(Variables.KMFG_Year, null);
		String day = getFormattedEEPROMValue(Variables.KMFG_Day, null);
		if (year != null && day != null) {
			int y = Integer.parseInt(year) + 2000;
			if (y >= 2090) {
				y -= 100; // 1990..99
			}
			int d = Integer.parseInt(day) + 1;
			Calendar cal = Calendar.getInstance();
			cal.set(Calendar.YEAR, y);
			cal.set(Calendar.DAY_OF_YEAR, d);
			java.text.DateFormat df = DateFormat.getDateFormat(context);
			return df.format(cal.getTime());
		}
		return UNKNOWN;
	}

	public String getCountryId() {
		String id = getFormattedEEPROMValue(Variables.Country_ID, UNKNOWN);
		if ("255".equals(id)) {
			id = String.format("S%s-M%s-V%s",
					getFormattedEEPROMValue(Variables.KID_Series, "?"),
					getFormattedEEPROMValue(Variables.KID_Market, "?"),
					getFormattedEEPROMValue(Variables.KID_Version, "?"));
		}
		return id;
	}

	public String getCalibrationId() {
		return getFormattedEEPROMValue(Variables.Cal_ID, UNKNOWN);
	}

	public String getLayoutRevision() {
		return getFormattedEEPROMValue(Variables.CSR, UNKNOWN);
	}

	public boolean isEepromRead() {
		return eeprom != null && eeprom.isEepromRead();
	}

	public boolean setEEPROMValue(Variable var) {
		try {
			byte[] bytes = eeprom.getBytes();
			var.updateValue(bytes);
			eeprom.touch(var.getOffset(), bytes.length);
		} catch (Exception e) {
			Log.w(TAG, "Unable to update value. " + e.getLocalizedMessage());
			return false;
		}
		return true;
	}

	public boolean setEEPROMBits(BitSet bitset) {
		byte[] bytes = eeprom.getBytes();
		if (bitset.updateValue(bytes)) {
			eeprom.touch(bitset.getOffset(), bytes.length);
		}
		return true;
	}

}
