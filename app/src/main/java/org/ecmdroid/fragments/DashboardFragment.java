/*
 EcmDroid - Android Diagnostic Tool for Buell Motorcycles
 Dashboard fragment (added in this fork)

 This program is free software; you can redistribute it and/or
 modify it under the terms of the GNU General Public License
 as published by the Free Software Foundation; either version 3
 of the License, or (at your option) any later version.
 */
package org.ecmdroid.fragments;

import android.app.Activity;
import android.app.AlertDialog;
import android.app.Fragment;
import android.content.BroadcastReceiver;
import android.content.ComponentName;
import android.content.Context;
import android.content.DialogInterface;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.ServiceConnection;
import android.content.SharedPreferences;
import android.content.pm.ActivityInfo;
import android.content.res.Configuration;
import android.os.Bundle;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Log;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.widget.Toast;

import androidx.annotation.Nullable;
import androidx.core.view.WindowCompat;
import androidx.core.view.WindowInsetsCompat;
import androidx.core.view.WindowInsetsControllerCompat;

import com.google.android.material.floatingactionbutton.FloatingActionButton;

import org.ecmdroid.ECM;
import org.ecmdroid.EcmDroidService;
import org.ecmdroid.Error;
import org.ecmdroid.Error.ErrorType;
import org.ecmdroid.R;
import org.ecmdroid.Variable;
import org.ecmdroid.activities.MainActivity;
import org.ecmdroid.task.FetchTask;
import org.ecmdroid.widgets.DashboardView;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileReader;
import java.io.FileWriter;
import java.io.IOException;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Date;
import java.util.LinkedList;
import java.util.List;
import java.util.Locale;

/**
 * Dashboard screen (landscape). Reuses the ECM connection and the runtime-data
 * reader thread of {@link EcmDroidService}: it never talks to the adapter itself.
 *
 * Alert limits (RPM redline, engine temperature) are read from the ECM's own
 * EEPROM once it has been fetched in the EEPROM screen. Until then there is no
 * redline zone and no temperature alert.
 */
public class DashboardFragment extends Fragment {

	private static final String TAG = "Dashboard";

	// Gauge scale used until the ECM limits are known.
	private static final float DEFAULT_RPM_MAX = 8000f;

	// Battery alerts only apply with the engine running (charging system check).
	// Generic rules of thumb for a 12 V system, not a Buell specification.
	private static final double RUNNING_RPM = 500;
	private static final double BAT_WARN_RUNNING = 13.0;
	private static final double BAT_DANGER_RUNNING = 12.0;

	// Gear correction. The ECM's own gear value is right in 1st-3rd but reads one gear
	// low in 4th and 5th on this bike, so from 3rd up we also compare RPM / speed
	// with the expected value of each gear.
	// Expected rpm per km/h for 1st..5th: XB9R overall ratios (10.688, 7.635, 5.678,
	// 4.706, 4.036) with a 180/55-17 rear tire. To calibrate, ride at a steady speed
	// in each gear and read the "kNN" value shown under GEAR.
	private static final double[] GEAR_K = {90.9, 64.9, 48.3, 40.0, 34.3};
	private static final double GEAR_TOLERANCE = 0.07;  // ~7 % (in ln units)
	private static final double GEAR_MIN_KPH = 15;
	private static final double GEAR_MIN_RPM = 1500;
	private static final int GEAR_STABLE_SAMPLES = 4;

	// Data is considered frozen if no runtime packet arrives for this long.
	private static final long STALE_MS = 1500;
	private static final long STATUS_INTERVAL_MS = 500;

	// O2 sensor: the narrowband voltage swings rich/lean all the time in closed loop, so the colour
	// follows a smoothed value (about 1 s) compared with the ECM's own rich/lean thresholds.
	private static final double O2_SMOOTH = 0.15; // weight of each new sample
	private static final double MPH_TO_KPH = 1.609344;

	private static final String PREFS = "dashboard_trip";
	private static final long ERROR_CHECK_MS = 2000;
	private static final long TRIP_SAVE_MS = 15000;
	private static final int MAX_PAUSES = 200;
	private static final long MAX_PAUSE_MS = 120000; // longer gaps are reconnections, not pauses
	private static final double MIN_BAT_RPM = 900; // ignore cranking dips for the battery minimum

	private ECM ecm;
	private DashboardView dash;
	private EcmDroidService service;
	private boolean receiverRegistered;
	private final Handler handler = new Handler(Looper.getMainLooper());

	// Link diagnostics (long-press the screen to show them)
	private long lastPacketMs;        // 0 = none yet
	private long maxGapMs;
	private long windowStartMs;
	private long packetsInWindow;
	private double packetRate;
	private boolean showDiag;

	// The dashboard instance that is on screen. When the activity is recreated (rotation) the old and the new
	// instance can overlap, and the old one's onPause may run AFTER the new one's onResume; only the active
	// instance is allowed to undo the full-screen styling, the orientation lock and the reading.
	private static DashboardFragment active;

	// Full-bleed look: the app's content frame has a 16 dp padding and a white background
	private boolean frameStyled;

	// Trip statistics (kept across app restarts)
	private double tripKm;
	private long tripMoveMs;
	private double maxSpeed;
	private double maxRpm;
	private double maxClt;
	private double minBatRunning = Double.NaN;
	private long lastTripMs;   // 0 = no previous sample
	private long lastSaveMs;

	// Active faults (from the ECM's current-error bytes)
	private List<Error> currentErrors = new ArrayList<Error>();
	private long lastErrorCheckMs;

	// Data pauses (gap between runtime packets longer than STALE_MS)
	private static class PauseEvent {
		long endWallMs;
		double seconds;
		Double speed;
		Double rpm;
		Double battery;
		Double clt;
		long failures;
	}

	private final LinkedList<PauseEvent> pauses = new LinkedList<PauseEvent>();
	private int pauseCount;
	private long failuresAtLastPacket;
	private Double lastSpeed;
	private Double lastRpm;
	private Double lastBat;
	private Double lastClt;

	// Automatic EEPROM fetch (gives us the ECM's own RPM / temperature limits)
	private boolean fetching;
	private boolean fetchAttempted;
	private long fetchRetryAfterMs;
	private static final long FETCH_RETRY_MS = 15000;

	private int shownGear = -1;
	private int pendingGear = -1;
	private int pendingCount;

	// ECM limits (EEPROM). NaN = unknown. Reloaded periodically while connected so an
	// ECM swap, a fresh EEPROM fetch or a local limit edit cannot leave stale values.
	private boolean limitsActive;
	private long lastLimitsLoadMs;
	private String limitsLogKey;
	private static final long LIMITS_RELOAD_MS = 2000;
	private double cltWarn = Double.NaN;    // CEL starts flashing above this
	private double cltDanger = Double.NaN;  // soft temperature limit trigger
	private double rpmRedline = Double.NaN; // soft RPM limit trigger
	private double o2RichV = Double.NaN;   // KO2_Rich: voltage that means rich
	private double o2LeanV = Double.NaN;   // KO2_Lean: voltage that means lean
	private double o2Avg = Double.NaN;     // smoothed O2 voltage

	private final ServiceConnection serviceConnection = new ServiceConnection() {
		@Override
		public void onServiceConnected(ComponentName name, IBinder binder) {
			service = ((EcmDroidService.EcmDroidBinder) binder).getService();
			ensureReading();
		}

		@Override
		public void onServiceDisconnected(ComponentName name) {
			service = null;
		}
	};

	private final BroadcastReceiver receiver = new BroadcastReceiver() {
		@Override
		public void onReceive(Context context, Intent intent) {
			long now = SystemClock.elapsedRealtime();
			if (lastPacketMs != 0) {
				long gap = now - lastPacketMs;
				if (gap > maxGapMs) {
					maxGapMs = gap;
				}
				if (gap > STALE_MS && gap < MAX_PAUSE_MS) {
					recordPause(gap);
				}
			}
			lastPacketMs = now;
			failuresAtLastPacket = service != null ? service.getReadFailures() : 0;
			packetsInWindow++;
			updateValues();
		}
	};

	private final Runnable statusTask = new Runnable() {
		@Override
		public void run() {
			keepStyle();
			maybeFetch();
			ensureReading();
			loadLimits();
			updateStatus();
			handler.postDelayed(this, STATUS_INTERVAL_MS);
		}
	};

	@Nullable
	@Override
	public View onCreateView(LayoutInflater inflater, ViewGroup container, Bundle savedInstanceState) {
		dash = new DashboardView(getActivity());
		dash.setRpmScale(DEFAULT_RPM_MAX, DEFAULT_RPM_MAX); // no redline until known
		setLabels();
		dash.setOnClickListener(new View.OnClickListener() {
			@Override
			public void onClick(View v) {
				showDetails();
			}
		});
		dash.setOnLongClickListener(new View.OnLongClickListener() {
			@Override
			public boolean onLongClick(View v) {
				showDiag = !showDiag;
				maxGapMs = 0;
				updateStatus();
				return true;
			}
		});
		return dash;
	}

	@Override
	public void onCreate(Bundle savedInstanceState) {
		super.onCreate(savedInstanceState);
		ecm = ECM.getInstance(getActivity());
		loadTrip();
		getActivity().bindService(new Intent(getActivity(), EcmDroidService.class),
				serviceConnection, Context.BIND_AUTO_CREATE);
	}

	@Override
	public void onResume() {
		super.onResume();
		MainActivity activity = (MainActivity) getActivity();
		activity.setTitle("Dashboard");
		activity.updateConnectButton();
		// Landscape only while the dashboard is on screen
		active = this;
		activity.setRequestedOrientation(ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE);
		styleFrame(true);
		if (!receiverRegistered) {
			getActivity().registerReceiver(receiver,
					new IntentFilter(EcmDroidService.REALTIME_DATA), Context.RECEIVER_NOT_EXPORTED);
			receiverRegistered = true;
		}
		lastPacketMs = 0;
		lastTripMs = 0;
		o2Avg = Double.NaN;
		windowStartMs = SystemClock.elapsedRealtime();
		packetsInWindow = 0;
		handler.post(statusTask);
	}

	@Override
	public void onPause() {
		handler.removeCallbacks(statusTask);
		saveTrip();
		if (receiverRegistered) {
			try {
				getActivity().unregisterReceiver(receiver);
			} catch (IllegalArgumentException e) {
				Log.w(TAG, "Receiver was not registered", e);
			}
			receiverRegistered = false;
		}
		if (active == this) {
			if (service != null) {
				service.stopReading(); // keeps running if a log recording is active
			}
			styleFrame(false);
			// Release the orientation lock, but not during the rotation itself
			Activity activity = getActivity();
			if (activity != null && !activity.isChangingConfigurations()) {
				activity.setRequestedOrientation(ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED);
			}
			active = null;
		}
		super.onPause();
	}

	@Override
	public void onDestroy() {
		if (active == this) {
			active = null;
		}
		super.onDestroy();
		getActivity().unbindService(serviceConnection);
	}

	/**
	 * Reads the whole EEPROM once per connection, as soon as the dashboard is open, so the
	 * ECM limits are available without going to the EEPROM screen. Runs only when the
	 * EEPROM has not been read yet, and only once the screen is already in landscape (so
	 * the rotation can't restart the activity in the middle of the progress dialog).
	 */
	private void maybeFetch() {
		if (!ecm.isConnected()) {
			fetchAttempted = false; // new connection -> fetch again
			fetchRetryAfterMs = 0;
			return;
		}
		if (fetching || fetchAttempted || ecm.getEEPROM() == null || ecm.isEepromRead()) {
			return;
		}
		// Never start an automatic fetch over unsaved EEPROM changes: FetchTask would ask
		// for confirmation, and cancelling it would leave fetching=true with no callback.
		// The dashboard keeps reading live data; the fetch starts once the changes are
		// saved/discarded and the EEPROM is no longer touched.
		if (ecm.getEEPROM().isTouched()) {
			return;
		}
		if (SystemClock.elapsedRealtime() < fetchRetryAfterMs) {
			return;
		}
		if (getResources().getConfiguration().orientation != Configuration.ORIENTATION_LANDSCAPE) {
			return;
		}
		Activity activity = getActivity();
		if (activity == null || activity.isFinishing()) {
			return;
		}
		fetching = true;
		fetchAttempted = true;
		if (service != null) {
			service.stopReading(); // keep the serial link free while the pages are read
		}
		new FetchTask(activity) {
			@Override
			protected void onPostExecute(Exception result) {
				super.onPostExecute(result);
				fetching = false;
				lastPacketMs = 0;
				if (result != null) {
					Log.w(TAG, "Automatic EEPROM fetch failed", result);
					// Allow another attempt later instead of staying without limits
					// until the dashboard is recreated.
					fetchAttempted = false;
					fetchRetryAfterMs = SystemClock.elapsedRealtime() + FETCH_RETRY_MS;
				} else {
					fetchRetryAfterMs = 0;
				}
			}
		}.start();
	}

	/** Hides the status bar and the navigation buttons (a swipe from the edge shows them briefly). */
	private static void hideSystemBars(Window window) {
		if (window == null) {
			return;
		}
		WindowInsetsControllerCompat c = WindowCompat.getInsetsController(window, window.getDecorView());
		c.setSystemBarsBehavior(WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE);
		c.hide(WindowInsetsCompat.Type.systemBars());
	}

	private static void showSystemBars(Window window) {
		if (window == null) {
			return;
		}
		WindowCompat.getInsetsController(window, window.getDecorView())
				.show(WindowInsetsCompat.Type.systemBars());
	}

	/** Shows a dialog without letting the system bars pop back up while it is open or after it closes. */
	private void showImmersive(AlertDialog.Builder builder) {
		AlertDialog dialog = builder.create();
		dialog.setOnDismissListener(new DialogInterface.OnDismissListener() {
			@Override
			public void onDismiss(DialogInterface d) {
				Activity a = getActivity();
				if (frameStyled && a != null) {
					hideSystemBars(a.getWindow());
				}
			}
		});
		dialog.show();
		hideSystemBars(dialog.getWindow());
	}

	/**
	 * Removes the white margins around the dashboard (the app's content frame has padding and
	 * a white background) and makes the connect button smaller and translucent so it covers
	 * less of the tiles. Everything is restored when the dashboard is left.
	 */
	private void styleFrame(boolean on) {
		Activity activity = getActivity();
		if (activity == null) {
			return;
		}
		View frame = activity.findViewById(R.id.content_frame);
		FloatingActionButton fab = findFab(activity);
		if (on && !frameStyled) {
			if (frame != null) {
				frame.setPadding(0, 0, 0, 0);
				frame.setBackgroundColor(0xFF0B0D10);
			}
			if (fab != null) {
				fab.setSize(FloatingActionButton.SIZE_MINI);
				fab.setAlpha(0.75f);
			}
			hideSystemBars(activity.getWindow());
			frameStyled = true;
		} else if (!on && frameStyled) {
			if (frame != null) {
				// Same values as res/layout/content.xml; its background is the window's (none)
				int h = activity.getResources().getDimensionPixelSize(R.dimen.activity_horizontal_margin);
				int v = activity.getResources().getDimensionPixelSize(R.dimen.activity_vertical_margin);
				frame.setPadding(h, v, h, v);
				frame.setBackground(null);
			}
			if (fab != null) {
				fab.setSize(FloatingActionButton.SIZE_AUTO);
				fab.setAlpha(1f);
			}
			showSystemBars(activity.getWindow());
			frameStyled = false;
		}
	}

	private static FloatingActionButton findFab(Activity activity) {
		View v = activity.findViewById(R.id.fab);
		return v instanceof FloatingActionButton ? (FloatingActionButton) v : null;
	}

	/** Re-applies the styling if something undid it (e.g. the connect button's show animation resets its alpha). */
	private void keepStyle() {
		Activity activity = getActivity();
		if (activity == null || active != this) {
			return;
		}
		View frame = activity.findViewById(R.id.content_frame);
		if (!frameStyled || (frame != null && (frame.getPaddingLeft() != 0 || frame.getPaddingTop() != 0))) {
			frameStyled = false;
			styleFrame(true);
			return;
		}
		FloatingActionButton fab = findFab(activity);
		if (fab != null) {
			if (fab.getSize() != FloatingActionButton.SIZE_MINI) {
				fab.setSize(FloatingActionButton.SIZE_MINI);
			}
			if (fab.getVisibility() == View.VISIBLE && fab.getAlpha() > 0.8f) {
				fab.setAlpha(0.75f);
			}
		}
	}

	private void ensureReading() {
		if (!fetching && service != null && ecm.isConnected() && !service.isReading()) {
			service.startReading();
		}
	}

	private void updateStatus() {
		long now = SystemClock.elapsedRealtime();
		if (now - windowStartMs >= 2000) {
			packetRate = packetsInWindow * 1000.0 / (now - windowStartMs);
			packetsInWindow = 0;
			windowStartMs = now;
		}
		boolean stale = ecm.isConnected() && !fetching && lastPacketMs != 0
				&& now - lastPacketMs > STALE_MS;
		dash.setStale(stale);
		if (!ecm.isConnected()) {
			lastPacketMs = 0;
			dash.setStatus("ECM disconnected - connect with the button below");
		} else if (ecm.getEEPROM() == null) {
			dash.setStatus("Connected - waiting for ECM data...");
		} else if (stale) {
			dash.setStatus(String.format(Locale.US, "NO ECM DATA for %.1f s",
					(now - lastPacketMs) / 1000.0));
		} else if (showDiag) {
			long failures = service != null ? service.getReadFailures() : 0;
			dash.setStatus(String.format(Locale.US,
					"%.1f packets/s | faults %d | longest pause %.1f s | %d pauses",
					packetRate, failures, maxGapMs / 1000.0, pauseCount));
		} else {
			dash.setStatus("");
		}
		refreshErrors(now);
		dash.setTripText(String.format(Locale.US, "TRIP %.1f km", tripKm));
		dash.refresh();
	}

	/**
	 * Reads RPM, temperature and O2 limits from the ECM's EEPROM. Reloaded every
	 * {@link #LIMITS_RELOAD_MS} while connected (the lookups are cached), so swapping
	 * ECMs, fetching the EEPROM again or editing a limit cannot leave stale values.
	 * Partial results are kept as-is: unknown groups stay NaN and are retried on the
	 * next reload instead of being marked as loaded forever.
	 */
	private void loadLimits() {
		if (!ecm.isConnected() || !ecm.isEepromRead()) {
			clearLimits();
			return;
		}
		long now = SystemClock.elapsedRealtime();
		if (limitsActive && now - lastLimitsLoadMs < LIMITS_RELOAD_MS) {
			return;
		}
		lastLimitsLoadMs = now;
		try {
			Double softRpm = eeNum("KRPM_Soft_Hi");
			Double hardRpm = eeNum("KRPM_Hard_Hi");
			Double celTemp = eeNum("KTemp_CEL_Flash_Hi");
			Double softTemp = eeNum("KTemp_Soft_Hi");
			Double o2Rich = eeNum("KO2_Rich");
			Double o2Lean = eeNum("KO2_Lean");

			if (inRange(softRpm, 3000, 12000)) {
				double top = inRange(hardRpm, 3000, 12000) ? hardRpm : softRpm;
				float max = (float) (Math.ceil((top + 500.0) / 1000.0) * 1000.0);
				if (dash != null) {
					dash.setRpmScale(max, softRpm.floatValue());
				}
				rpmRedline = softRpm;
			} else {
				rpmRedline = Double.NaN;
				if (dash != null) {
					dash.setRpmScale(DEFAULT_RPM_MAX, DEFAULT_RPM_MAX);
				}
			}
			cltWarn = inRange(celTemp, 50, 300) ? celTemp : Double.NaN;
			cltDanger = inRange(softTemp, 50, 300) ? softTemp : Double.NaN;
			if (inRange(o2Rich, 0.05, 1.2) && inRange(o2Lean, 0.05, 1.2) && o2Lean < o2Rich) {
				o2RichV = o2Rich;
				o2LeanV = o2Lean;
			} else {
				o2RichV = Double.NaN;
				o2LeanV = Double.NaN;
			}
			limitsActive = true;

			String key = ecm.getVersion() + "|" + softRpm + "|" + hardRpm + "|" + celTemp
					+ "|" + softTemp + "|" + o2Rich + "|" + o2Lean;
			if (!key.equals(limitsLogKey)) {
				limitsLogKey = key;
				Log.i(TAG, "Limits: softRpm=" + softRpm + " hardRpm=" + hardRpm
						+ " celTemp=" + celTemp + " softTemp=" + softTemp
						+ " o2Rich=" + o2Rich + " o2Lean=" + o2Lean);
			}
		} catch (Exception e) {
			// Keep whatever was loaded before; the next reload retries.
			Log.w(TAG, "Unable to read ECM limits", e);
		}
	}

	private void clearLimits() {
		if (!limitsActive && Double.isNaN(rpmRedline) && Double.isNaN(cltWarn)
				&& Double.isNaN(cltDanger) && Double.isNaN(o2RichV) && Double.isNaN(o2LeanV)) {
			return;
		}
		limitsActive = false;
		lastLimitsLoadMs = 0;
		limitsLogKey = null;
		cltWarn = Double.NaN;
		cltDanger = Double.NaN;
		rpmRedline = Double.NaN;
		o2RichV = Double.NaN;
		o2LeanV = Double.NaN;
		if (dash != null) {
			dash.setRpmScale(DEFAULT_RPM_MAX, DEFAULT_RPM_MAX);
		}
	}

	private Double eeNum(String varname) {
		Variable v = ecm.getEEPROMValue(varname);
		if (v == null) {
			return null;
		}
		Object raw = v.getRawValue();
		return raw instanceof Number ? ((Number) raw).doubleValue() : null;
	}

	private static boolean inRange(Double v, double min, double max) {
		return v != null && v >= min && v <= max;
	}

	private void setLabels() {
		dash.setTile(0, "ENGINE TEMP.", "--", "\u00B0C", DashboardView.NORMAL);
		dash.setTile(1, "AIR TEMP.", "--", "\u00B0C", DashboardView.NORMAL);
		dash.setTile(2, "BATTERY", "--", "V", DashboardView.NORMAL);
		dash.setTile(3, "O2 SENSOR (V)", "--", "", DashboardView.NORMAL);
		dash.setTile(4, "AFV", "--", "%", DashboardView.NORMAL);
		dash.setCenter("--", "km/h");
		dash.setTile(5, "GEAR", "--", "", DashboardView.NORMAL);
	}

	private void updateValues() {
		if (dash == null || ecm == null || ecm.getEEPROM() == null) {
			return;
		}
		try {
			Double rpm = num("RPM");
			if (rpm != null) {
				dash.setRpm(rpm.floatValue());
			}
			boolean running = rpm != null && rpm > RUNNING_RPM;

			Double clt = num("CLT");
			dash.setTile(0, "ENGINE TEMP.", fmt(clt, 0), "\u00B0C", high(clt, cltWarn, cltDanger));

			Double mat = num("MAT");
			dash.setTile(1, "AIR TEMP.", fmt(mat, 0), "\u00B0C", DashboardView.NORMAL);

			Double bat = num("Batt. Voltg.");
			dash.setTile(2, "BATTERY", fmt(bat, 1), "V",
					running ? low(bat, BAT_WARN_RUNNING, BAT_DANGER_RUNNING) : DashboardView.NORMAL);

			// O2 sensor (rear cylinder, else front). Colour: red = rich, blue = lean, green = normal.
			// Thresholds come from the ECM (KO2_Rich / KO2_Lean, after the EEPROM fetch); gray while the
			// ECM says the sensor is not active (cold sensor / engine stopped).
			Double o2 = num("O2");
			if (o2 == null) {
				o2 = num("O21");
			}
			Double flags1 = num("Flags1"); // bit 1 = "O2 Sensor Active"
			boolean o2Active = flags1 == null || ((flags1.intValue() >> 1) & 1) == 1;
			if (o2 == null || !o2Active) {
				o2Avg = Double.NaN;
			} else {
				o2Avg = Double.isNaN(o2Avg) ? o2 : o2Avg + O2_SMOOTH * (o2 - o2Avg);
			}
			int o2State;
			String o2Word;
			if (o2 == null) {
				o2State = DashboardView.NORMAL;
				o2Word = "";
			} else if (!o2Active) {
				o2State = DashboardView.INACTIVE;
				o2Word = "inactive";
			} else if (Double.isNaN(o2RichV) || Double.isNaN(o2LeanV)) {
				o2State = DashboardView.NORMAL; // limits not loaded yet: no verdict
				o2Word = "";
			} else if (o2Avg >= o2RichV) {
				o2State = DashboardView.DANGER;
				o2Word = "RICH";
			} else if (o2Avg <= o2LeanV) {
				o2State = DashboardView.LEAN;
				o2Word = "LEAN";
			} else {
				o2State = DashboardView.GOOD;
				o2Word = "OK";
			}
			dash.setTile(3, "O2 SENSOR (V)", fmt(o2Active && !Double.isNaN(o2Avg) ? Double.valueOf(o2Avg) : o2, 2),
					o2Word, o2State);

			// Vehicle speed only exists on DDFI-3 ECMs. Otherwise show engine load.
			Double kph = num("speed kph");
			if (kph == null) {
				Double mph = num("speed mph");
				if (mph != null) {
					kph = mph * MPH_TO_KPH;
				}
			}
			if (kph != null) {
				// Speed in the big gauge; the arc already shows RPM
				dash.setCenter(fmt(kph, 0), "km/h");
			} else {
				// No speed on this ECM: RPM stays in the centre of the gauge
				dash.setCenter(fmt(rpm, 0), "RPM");
			}
			// Adaptive fuel value (rear cylinder, else front): 100% is nominal.
			Double afv = num("AFV");
			if (afv == null) {
				afv = num("AFV1");
			}
			dash.setTile(4, "AFV", fmt(afv, 1), "%", DashboardView.NORMAL);

			updateTrip(kph, rpm, clt, bat);

			// Gear (DDFI-3): ECM value, corrected from 3rd up using RPM / speed. 0 = "N".
			Double gear = num("Gear");
			String gearText = "--";
			String gearUnit = "";
			if (gear != null) {
				int g = stableGear(resolveGear(gear.intValue(), rpm, kph));
				gearText = g == 0 ? "N" : String.valueOf(g);
				if (rpm != null && kph != null && kph >= GEAR_MIN_KPH && rpm >= GEAR_MIN_RPM) {
					gearUnit = "k" + Math.round(rpm / kph);
				}
			}
			dash.setTile(5, "GEAR", gearText, gearUnit, DashboardView.NORMAL);
		} catch (Exception e) {
			Log.e(TAG, "updateValues failed", e);
		}
		dash.refresh();
	}

	// ------------------------------------------------------------------
	// Faults
	// ------------------------------------------------------------------

	/** Re-reads the ECM's current errors every few seconds and updates the red badge. */
	private void refreshErrors(long now) {
		if (!ecm.isConnected()) {
			if (!currentErrors.isEmpty()) {
				currentErrors = new ArrayList<Error>();
			}
			dash.setAlert("");
			return;
		}
		// Same freshness rule as the values: during a fetch or a data pause the fault
		// badge would be showing old information, so clear it instead.
		if (fetching || ecm.getEEPROM() == null || ecm.getRuntimeData() == null
				|| lastPacketMs == 0 || now - lastPacketMs > STALE_MS) {
			if (!currentErrors.isEmpty()) {
				currentErrors = new ArrayList<Error>();
			}
			dash.setAlert("");
			return;
		}
		if (now - lastErrorCheckMs < ERROR_CHECK_MS) {
			return;
		}
		lastErrorCheckMs = now;
		try {
			Collection<Error> errors = ecm.getErrors(ErrorType.CURRENT);
			currentErrors = errors == null ? new ArrayList<Error>() : new ArrayList<Error>(errors);
		} catch (Exception e) {
			Log.w(TAG, "Unable to read current errors", e);
			currentErrors = new ArrayList<Error>();
			dash.setAlert("");
			return;
		}
		if (currentErrors.isEmpty()) {
			dash.setAlert("");
		} else {
			String code = currentErrors.get(0).getCode();
			dash.setAlert("FAULT " + (code == null || code.isEmpty() ? "?" : code)
					+ (currentErrors.size() > 1 ? " +" + (currentErrors.size() - 1) : ""));
		}
	}

	private static String errorsText(Collection<Error> errors) {
		if (errors == null) {
			return "  (no ECM data)\n";
		}
		if (errors.isEmpty()) {
			return "  none\n";
		}
		StringBuilder sb = new StringBuilder();
		for (Error e : errors) {
			sb.append("  ").append(e.getCode()).append(" | ").append(e.getDescription()).append('\n');
		}
		return sb.toString();
	}

	// ------------------------------------------------------------------
	// Trip statistics
	// ------------------------------------------------------------------

	private void updateTrip(Double kph, Double rpm, Double clt, Double bat) {
		long now = SystemClock.elapsedRealtime();
		long dt = lastTripMs == 0 ? 0 : now - lastTripMs;
		lastTripMs = now;
		if (kph != null && dt > 0 && dt <= 2000) {
			tripKm += kph * dt / 3600000.0;
			if (kph > 3) {
				tripMoveMs += dt;
			}
		}
		if (kph != null && kph > maxSpeed && kph < 300) {
			maxSpeed = kph;
		}
		if (rpm != null && rpm > maxRpm && rpm < 15000) {
			maxRpm = rpm;
		}
		if (clt != null && clt > maxClt && clt < 300) {
			maxClt = clt;
		}
		if (rpm != null && rpm > MIN_BAT_RPM && bat != null && bat > 5
				&& (Double.isNaN(minBatRunning) || bat < minBatRunning)) {
			minBatRunning = bat;
		}
		lastSpeed = kph;
		lastRpm = rpm;
		lastBat = bat;
		lastClt = clt;
		if (now - lastSaveMs > TRIP_SAVE_MS) {
			lastSaveMs = now;
			saveTrip();
		}
	}

	private SharedPreferences prefs() {
		return getActivity().getSharedPreferences(PREFS, Context.MODE_PRIVATE);
	}

	private void saveTrip() {
		if (getActivity() == null) {
			return;
		}
		prefs().edit()
				.putLong("tripKm", Double.doubleToRawLongBits(tripKm))
				.putLong("tripMoveMs", tripMoveMs)
				.putLong("maxSpeed", Double.doubleToRawLongBits(maxSpeed))
				.putLong("maxRpm", Double.doubleToRawLongBits(maxRpm))
				.putLong("maxClt", Double.doubleToRawLongBits(maxClt))
				.putLong("minBat", Double.doubleToRawLongBits(minBatRunning))
				.apply();
	}

	private void loadTrip() {
		SharedPreferences p = prefs();
		tripKm = Double.longBitsToDouble(p.getLong("tripKm", Double.doubleToRawLongBits(0.0)));
		tripMoveMs = p.getLong("tripMoveMs", 0);
		maxSpeed = Double.longBitsToDouble(p.getLong("maxSpeed", Double.doubleToRawLongBits(0.0)));
		maxRpm = Double.longBitsToDouble(p.getLong("maxRpm", Double.doubleToRawLongBits(0.0)));
		maxClt = Double.longBitsToDouble(p.getLong("maxClt", Double.doubleToRawLongBits(0.0)));
		minBatRunning = Double.longBitsToDouble(p.getLong("minBat", Double.doubleToRawLongBits(Double.NaN)));
	}

	private void resetTrip() {
		tripKm = 0;
		tripMoveMs = 0;
		maxSpeed = 0;
		maxRpm = 0;
		maxClt = 0;
		minBatRunning = Double.NaN;
		lastTripMs = 0;
		pauses.clear();
		pauseCount = 0;
		maxGapMs = 0;
		File f = pauseFile();
		if (f.exists() && !f.delete()) {
			Log.w(TAG, "Could not delete " + f);
		}
		saveTrip();
		dash.setTripText(String.format(Locale.US, "TRIP %.1f km", tripKm));
		dash.refresh();
	}

	// ------------------------------------------------------------------
	// Data pauses
	// ------------------------------------------------------------------

	private void recordPause(long gapMs) {
		PauseEvent e = new PauseEvent();
		e.endWallMs = System.currentTimeMillis();
		e.seconds = gapMs / 1000.0;
		e.speed = lastSpeed;
		e.rpm = lastRpm;
		e.battery = lastBat;
		e.clt = lastClt;
		long failuresNow = service != null ? service.getReadFailures() : 0;
		e.failures = failuresNow - failuresAtLastPacket;
		pauses.add(e);
		while (pauses.size() > MAX_PAUSES) {
			pauses.removeFirst();
		}
		pauseCount++;
		appendPauseToFile(e);
	}

	private static String pauseStart(PauseEvent e, String pattern) {
		long start = e.endWallMs - (long) (e.seconds * 1000);
		return new SimpleDateFormat(pattern, Locale.US).format(new Date(start));
	}

	private String pauseCsvLine(PauseEvent e) {
		return pauseStart(e, "dd/MM/yyyy HH:mm:ss") + ";"
				+ String.format(Locale.US, "%.1f", e.seconds) + ";"
				+ fmt(e.speed, 0) + ";" + fmt(e.rpm, 0) + ";" + fmt(e.battery, 1) + ";"
				+ fmt(e.clt, 0) + ";" + e.failures;
	}

	private File appFile(String name) {
		File dir = getActivity().getExternalFilesDir(null);
		if (dir == null) {
			dir = getActivity().getFilesDir();
		}
		return new File(dir, name);
	}

	private File pauseFile() {
		return appFile("pauses.csv");
	}

	private File historyFile() {
		return appFile("history.txt");
	}

	private File historyCsvFile() {
		return appFile("history.csv");
	}

	private void appendPauseToFile(PauseEvent e) {
		try {
			File f = pauseFile();
			boolean isNew = !f.exists() || f.length() == 0;
			FileWriter w = new FileWriter(f, true);
			try {
				if (isNew) {
					w.write("start;duration_s;speed_kmh;rpm;battery_v;engine_temp_c;faults_during_pause\n");
				}
				w.write(pauseCsvLine(e) + "\n");
			} finally {
				w.close();
			}
		} catch (IOException ex) {
			Log.w(TAG, "Could not write pause log", ex);
		}
	}

	private String readFile(File f) {
		if (!f.exists()) {
			return "";
		}
		StringBuilder sb = new StringBuilder();
		try {
			BufferedReader r = new BufferedReader(new FileReader(f));
			try {
				String line;
				while ((line = r.readLine()) != null) {
					sb.append(line).append('\n');
				}
			} finally {
				r.close();
			}
		} catch (IOException ex) {
			Log.w(TAG, "Could not read " + f, ex);
		}
		return sb.toString();
	}

	private String readPauseFile() {
		return readFile(pauseFile());
	}

	private void shareText(String subject, String chooserTitle, String text) {
		Intent i = new Intent(Intent.ACTION_SEND);
		i.setType("text/plain");
		i.putExtra(Intent.EXTRA_SUBJECT, subject);
		i.putExtra(Intent.EXTRA_TEXT, text);
		startActivity(Intent.createChooser(i, chooserTitle));
	}

	private void toast(String message) {
		if (getActivity() != null) {
			Toast.makeText(getActivity(), message, Toast.LENGTH_SHORT).show();
		}
	}

	private void sharePauses() {
		String text = readPauseFile();
		if (text.isEmpty()) {
			toast("No pauses recorded");
			return;
		}
		shareText("Dashboard data pauses", "Share pauses", text);
	}

	// ------------------------------------------------------------------
	// History (saved copies of the details panel)
	// ------------------------------------------------------------------

	/**
	 * Appends the details panel to history.txt and a one-line summary to history.csv.
	 * Both files live in the app's files folder and are not cleared by the trip reset.
	 */
	private boolean saveSnapshot(String text) {
		String stamp = new SimpleDateFormat("dd/MM/yyyy HH:mm:ss", Locale.US).format(new Date());
		String ecmId = "?";
		try {
			if (ecm.getEEPROM() != null) {
				ecmId = ecm.getId();
			}
		} catch (Exception e) {
			Log.w(TAG, "No ECM id for the history", e);
		}
		try {
			FileWriter w = new FileWriter(historyFile(), true);
			try {
				w.write("===== " + stamp + " | ECM " + ecmId + " =====\n" + text + "\n\n");
			} finally {
				w.close();
			}
			File csv = historyCsvFile();
			boolean isNew = !csv.exists() || csv.length() == 0;
			FileWriter cw = new FileWriter(csv, true);
			try {
				if (isNew) {
					cw.write("date;distance_km;moving_min;max_speed_kmh;max_rpm;max_engine_temp_c;"
							+ "min_battery_v;active_faults;pauses\n");
				}
				cw.write(stamp + ";" + String.format(Locale.US, "%.1f", tripKm) + ";" + (tripMoveMs / 60000) + ";"
						+ String.format(Locale.US, "%.0f", maxSpeed) + ";" + String.format(Locale.US, "%.0f", maxRpm) + ";"
						+ String.format(Locale.US, "%.0f", maxClt) + ";"
						+ (Double.isNaN(minBatRunning) ? "" : String.format(Locale.US, "%.1f", minBatRunning)) + ";"
						+ currentErrors.size() + ";" + pauseCount + "\n");
			} finally {
				cw.close();
			}
			return true;
		} catch (IOException e) {
			Log.w(TAG, "Could not save the history", e);
			return false;
		}
	}

	private void showHistory() {
		String text = readFile(historyFile());
		if (text.isEmpty()) {
			toast("The history is empty");
			return;
		}
		String shown = text.length() > 8000 ? "...\n" + text.substring(text.length() - 8000) : text;
		showImmersive(new AlertDialog.Builder(getActivity())
				.setTitle("History saved")
				.setMessage(shown)
				.setPositiveButton("Close", null)
				.setNeutralButton("Share", new DialogInterface.OnClickListener() {
					@Override
					public void onClick(DialogInterface dialog, int which) {
						shareHistory(false);
					}
				}));
	}

	private void shareHistory(boolean csv) {
		String text = readFile(csv ? historyCsvFile() : historyFile());
		if (text.isEmpty()) {
			toast("The history is empty");
			return;
		}
		shareText(csv ? "Dashboard history summary" : "Dashboard history",
				"Share history", text);
	}

	private void confirmDeleteHistory() {
		showImmersive(new AlertDialog.Builder(getActivity())
				.setTitle("Delete history?")
				.setMessage("All saved panels will be deleted.")
				.setNegativeButton(android.R.string.cancel, null)
				.setPositiveButton(android.R.string.ok, new DialogInterface.OnClickListener() {
					@Override
					public void onClick(DialogInterface dialog, int which) {
						historyFile().delete();
						historyCsvFile().delete();
						toast("History deleted");
					}
				}));
	}

	private void confirmReset() {
		showImmersive(new AlertDialog.Builder(getActivity())
				.setTitle("Reset trip and pauses?")
				.setMessage("The current panel will be saved to the history, then the distance, maximums, "
						+ "the minimum battery voltage and the pause log will be deleted.")
				.setNegativeButton(android.R.string.cancel, null)
				.setPositiveButton(android.R.string.ok, new DialogInterface.OnClickListener() {
					@Override
					public void onClick(DialogInterface dialog, int which) {
						boolean saved = false;
						if (tripKm > 0.05 || pauseCount > 0) {
							saved = saveSnapshot(currentDetailsText());
						}
						resetTrip();
						toast(saved ? "Trip reset (panel saved to history)" : "Trip reset");
					}
				}));
	}

	private void showMoreOptions() {
		final CharSequence[] items = {
				"Share pauses",
				"View saved history",
				"Share history",
				"Share summary (CSV)",
				"Delete history",
				"Reset trip and pauses"
		};
		showImmersive(new AlertDialog.Builder(getActivity())
				.setTitle("More options")
				.setItems(items, new DialogInterface.OnClickListener() {
					@Override
					public void onClick(DialogInterface dialog, int which) {
						switch (which) {
							case 0:
								sharePauses();
								break;
							case 1:
								showHistory();
								break;
							case 2:
								shareHistory(false);
								break;
							case 3:
								shareHistory(true);
								break;
							case 4:
								confirmDeleteHistory();
								break;
							default:
								confirmReset();
								break;
						}
					}
				})
				.setNegativeButton("Close", null));
	}

	// ------------------------------------------------------------------
	// Details dialog (tap on the dashboard)
	// ------------------------------------------------------------------

	/** Current or stored errors, or null when the ECM can't be read right now. */
	private Collection<Error> readErrors(ErrorType type) {
		try {
			if (ecm.isConnected() && ecm.getEEPROM() != null && !fetching) {
				return ecm.getErrors(type);
			}
		} catch (Exception e) {
			Log.w(TAG, "Unable to read errors", e);
		}
		return null;
	}

	private String currentDetailsText() {
		return detailsText(readErrors(ErrorType.CURRENT), readErrors(ErrorType.STORED));
	}

	private String detailsText(Collection<Error> current, Collection<Error> stored) {
		StringBuilder sb = new StringBuilder();
		sb.append("ACTIVE FAULTS\n").append(errorsText(current));
		sb.append("\nSTORED FAULTS\n").append(errorsText(stored));

		long mins = tripMoveMs / 60000;
		sb.append("\nTRIP\n");
		sb.append(String.format(Locale.US, "  Distance: %.1f km\n", tripKm));
		sb.append(String.format(Locale.US, "  Moving: %d h %02d min\n", mins / 60, mins % 60));
		sb.append(String.format(Locale.US, "  Max. speed: %.0f km/h\n", maxSpeed));
		sb.append(String.format(Locale.US, "  Max. RPM: %.0f\n", maxRpm));
		sb.append(String.format(Locale.US, "  Max. engine temp.: %.0f \u00B0C\n", maxClt));
		sb.append("  Min. battery (engine running): ")
				.append(Double.isNaN(minBatRunning) ? "--" : String.format(Locale.US, "%.1f V", minBatRunning))
				.append('\n');

		sb.append("\nDATA PAUSES: ").append(pauseCount).append('\n');
		int shown = 0;
		for (int i = pauses.size() - 1; i >= 0 && shown < 5; i--, shown++) {
			PauseEvent e = pauses.get(i);
			sb.append(String.format(Locale.US, "  %s | %.1f s | %s km/h | %s rpm\n",
					pauseStart(e, "dd/MM HH:mm:ss"), e.seconds, fmt(e.speed, 0), fmt(e.rpm, 0)));
		}
		return sb.toString();
	}

	private void showDetails() {
		final Activity activity = getActivity();
		if (activity == null || activity.isFinishing()) {
			return;
		}
		final String text = currentDetailsText();
		showImmersive(new AlertDialog.Builder(activity)
				.setTitle("Faults and trip")
				.setMessage(text)
				.setPositiveButton("Save", new DialogInterface.OnClickListener() {
					@Override
					public void onClick(DialogInterface dialog, int which) {
						toast(saveSnapshot(text) ? "Panel saved to history"
								: "Could not save the history");
					}
				})
				.setNeutralButton("More...", new DialogInterface.OnClickListener() {
					@Override
					public void onClick(DialogInterface dialog, int which) {
						showMoreOptions();
					}
				})
				.setNegativeButton("Close", null));
	}

	/** Fixes the ECM gear (which reads one low in 4th/5th) using RPM / speed. */
	private int resolveGear(int ecmGear, Double rpm, Double kph) {
		if (ecmGear < 3 || rpm == null || kph == null || kph < GEAR_MIN_KPH || rpm < GEAR_MIN_RPM) {
			return ecmGear;
		}
		double k = rpm / kph;
		int best = -1;
		double bestErr = Double.MAX_VALUE;
		for (int g = 3; g <= 5; g++) {
			double err = Math.abs(Math.log(k / GEAR_K[g - 1]));
			if (err < bestErr) {
				bestErr = err;
				best = g;
			}
		}
		return bestErr <= GEAR_TOLERANCE ? best : ecmGear;
	}

	/** Only changes the displayed gear after a few identical samples (no flicker). */
	private int stableGear(int g) {
		if (shownGear < 0 || g == shownGear) {
			shownGear = g;
			pendingGear = -1;
			return shownGear;
		}
		if (g == pendingGear) {
			if (++pendingCount >= GEAR_STABLE_SAMPLES) {
				shownGear = g;
				pendingGear = -1;
			}
		} else {
			pendingGear = g;
			pendingCount = 1;
		}
		return shownGear;
	}

	/** Returns the scaled value of the first runtime variable found, or null. */
	private Double num(String... names) {
		for (String name : names) {
			Variable v = ecm.getRuntimeValue(name);
			if (v != null) {
				Object raw = v.getRawValue();
				if (raw instanceof Number) {
					return ((Number) raw).doubleValue();
				}
			}
		}
		return null;
	}

	private static String fmt(Double v, int decimals) {
		if (v == null) {
			return "--";
		}
		return String.format(Locale.US, "%." + decimals + "f", v);
	}

	/** Higher is worse. NaN thresholds mean "unknown": no alert. */
	private static int high(Double v, double warn, double danger) {
		if (v == null) {
			return DashboardView.NORMAL;
		}
		if (!Double.isNaN(danger) && v >= danger) {
			return DashboardView.DANGER;
		}
		if (!Double.isNaN(warn) && v >= warn) {
			return DashboardView.WARN;
		}
		return DashboardView.NORMAL;
	}

	/** Lower is worse. */
	private static int low(Double v, double warn, double danger) {
		if (v == null) {
			return DashboardView.NORMAL;
		}
		return v <= danger ? DashboardView.DANGER : (v <= warn ? DashboardView.WARN : DashboardView.NORMAL);
	}
}
