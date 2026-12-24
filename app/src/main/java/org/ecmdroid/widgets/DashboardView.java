/*
 EcmDroid - Android Diagnostic Tool for Buell Motorcycles
 Dashboard view (added in this fork)

 This program is free software; you can redistribute it and/or
 modify it under the terms of the GNU General Public License
 as published by the Free Software Foundation; either version 3
 of the License, or (at your option) any later version.
 */
package org.ecmdroid.widgets;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.RectF;
import android.graphics.Typeface;
import android.os.Build;
import android.view.View;

/**
 * Simple dashboard: one big RPM arc gauge plus a grid of six value tiles.
 * Everything is drawn on a Canvas, so there are no layout resources involved.
 * In landscape the gauge is on the left and the tiles on the right; in
 * portrait the gauge is on top and the tiles below.
 */
public class DashboardView extends View {

	public static final int TILES = 6;
	public static final int NORMAL = 0;
	public static final int WARN = 1;
	public static final int DANGER = 2;
	public static final int GOOD = 3;      // green
	public static final int LEAN = 4;      // blue
	public static final int INACTIVE = 5;  // gray

	private static final int COLOR_BG = 0xFF0B0D10;
	private static final int COLOR_TRACK = 0xFF2A2F36;
	private static final int COLOR_TILE = 0xFF161A20;
	private static final int COLOR_TEXT = 0xFFFFFFFF;
	private static final int COLOR_DIM = 0xFF8A93A0;
	private static final int COLOR_REDZONE = 0x66E53935;
	private static final int COLOR_STALE = 0xFF5F6B7A;
	private static final int[] STATE_COLORS = {
			0xFF4FC3F7, // NORMAL (cyan)
			0xFFFFB300, // WARN (amber)
			0xFFE53935, // DANGER (red)
			0xFF43D17A, // GOOD (green)
			0xFF3D7BFF, // LEAN (blue)
			0xFF8A93A0  // INACTIVE (gray)
	};

	private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
	private final RectF rect = new RectF();
	private final RectF gaugeArea = new RectF();
	private final RectF tileArea = new RectF();
	private final float dp;

	private float rpm;
	private float rpmMax = 8000f;
	private float redline = 6800f;
	private String status = "";
	private boolean stale;
	private String alertText = "";
	private String tripText = "";
	private String centerValue = "--";
	private String centerUnit = "";
	private final String[] labels = new String[TILES];
	private final String[] values = new String[TILES];
	private final String[] units = new String[TILES];
	private final int[] states = new int[TILES];

	public DashboardView(Context context) {
		super(context);
		dp = context.getResources().getDisplayMetrics().density;
		setKeepScreenOn(true);
		if (Build.VERSION.SDK_INT >= 29) {
			setForceDarkAllowed(false); // keep our own colors, no OEM/system recoloring
		}
		for (int i = 0; i < TILES; i++) {
			labels[i] = "";
			values[i] = "--";
			units[i] = "";
		}
	}

	public void setRpmScale(float max, float redline) {
		this.rpmMax = max;
		this.redline = redline;
	}

	public void setRpm(float rpm) {
		this.rpm = rpm;
	}

	public void setTile(int index, String label, String value, String unit, int state) {
		if (index < 0 || index >= TILES) {
			return;
		}
		labels[index] = label;
		values[index] = value;
		units[index] = unit;
		states[index] = state;
	}

	/** Big number in the middle of the gauge (e.g. speed) and its unit. */
	public void setCenter(String value, String unit) {
		this.centerValue = value == null ? "--" : value;
		this.centerUnit = unit == null ? "" : unit;
	}

	/** Red badge under the speed (e.g. "FAULT P0107"); empty text hides it. */
	public void setAlert(String text) {
		this.alertText = text == null ? "" : text;
	}

	/** Small line under the speed (e.g. "TRIP 12.3 km"); empty text hides it. */
	public void setTripText(String text) {
		this.tripText = text == null ? "" : text;
	}

	/** True when no fresh data is arriving: values are dimmed and the status turns red. */
	public void setStale(boolean stale) {
		this.stale = stale;
	}

	public void setStatus(String status) {
		this.status = status == null ? "" : status;
	}

	/** Safe to call from any thread. */
	public void refresh() {
		postInvalidate();
	}

	@Override
	protected void onDraw(Canvas c) {
		c.drawColor(COLOR_BG);
		float w = getWidth();
		float h = getHeight();
		if (w > h) {
			gaugeArea.set(0, 26 * dp, w * 0.55f, h);
			tileArea.set(w * 0.55f, 0, w, h);
		} else {
			gaugeArea.set(0, 26 * dp, w, h * 0.52f);
			tileArea.set(0, h * 0.52f, w, h);
		}
		drawGauge(c, gaugeArea);
		drawTiles(c, tileArea);

		if (!status.isEmpty()) {
			paint.setStyle(Paint.Style.FILL);
			paint.setTypeface(Typeface.DEFAULT);
			paint.setTextAlign(Paint.Align.LEFT);
			paint.setColor(stale ? STATE_COLORS[DANGER] : COLOR_DIM);
			paint.setTextSize(14 * dp);
			c.drawText(status, 12 * dp, 22 * dp, paint);
		}
	}

	private void drawGauge(Canvas c, RectF area) {
		float cx = area.centerX();
		float cy = area.centerY();
		float r = Math.min(area.width(), area.height()) / 2f - 16 * dp;
		if (r <= 0) {
			return;
		}
		float sw = r * 0.13f;
		float rr = r - sw / 2f;
		rect.set(cx - rr, cy - rr, cx + rr, cy + rr);

		paint.setStyle(Paint.Style.STROKE);
		paint.setStrokeCap(Paint.Cap.BUTT);
		paint.setStrokeWidth(sw);

		// Track and redline zone
		paint.setColor(COLOR_TRACK);
		c.drawArc(rect, 135, 270, false, paint);
		float redStart = 135f + 270f * clamp01(redline / rpmMax);
		paint.setColor(COLOR_REDZONE);
		c.drawArc(rect, redStart, 405f - redStart, false, paint);

		// Current value
		float frac = clamp01(rpm / rpmMax);
		paint.setColor(rpm >= redline ? STATE_COLORS[DANGER] : STATE_COLORS[NORMAL]);
		if (frac > 0f) {
			c.drawArc(rect, 135, 270f * frac, false, paint);
		}

		// Ticks (every 1000 rpm) and labels (in thousands)
		float labelSize = r * 0.10f;
		paint.setStrokeWidth(2 * dp);
		paint.setTextSize(labelSize);
		paint.setTextAlign(Paint.Align.CENTER);
		paint.setTypeface(Typeface.DEFAULT);
		float r1 = r - sw - 4 * dp;
		float r2 = r1 - 8 * dp;
		float rl = r2 - labelSize * 0.9f;
		for (int k = 0; k * 1000f <= rpmMax; k++) {
			double ang = Math.toRadians(135.0 + 270.0 * (k * 1000f) / rpmMax);
			float cos = (float) Math.cos(ang);
			float sin = (float) Math.sin(ang);
			paint.setStyle(Paint.Style.STROKE);
			paint.setColor(COLOR_DIM);
			c.drawLine(cx + cos * r1, cy + sin * r1, cx + cos * r2, cy + sin * r2, paint);
			paint.setStyle(Paint.Style.FILL);
			c.drawText(String.valueOf(k), cx + cos * rl, cy + sin * rl + labelSize / 3f, paint);
		}

		// Center readout (speed): large number, shrunk to fit inside the arc
		paint.setStyle(Paint.Style.FILL);
		paint.setColor(stale ? COLOR_STALE : (rpm >= redline ? STATE_COLORS[DANGER] : STATE_COLORS[NORMAL]));
		paint.setTypeface(Typeface.DEFAULT_BOLD);
		paint.setTextAlign(Paint.Align.CENTER);
		float size = r * 0.62f;
		paint.setTextSize(size);
		float maxWidth = r * 1.15f;
		float mw = paint.measureText(centerValue);
		if (mw > maxWidth) {
			size *= maxWidth / mw;
			paint.setTextSize(size);
		}
		c.drawText(centerValue, cx, cy + size * 0.30f, paint);
		paint.setTypeface(Typeface.DEFAULT);
		paint.setColor(COLOR_DIM);
		paint.setTextSize(r * 0.13f);
		c.drawText(centerUnit, cx, cy + size * 0.30f + r * 0.20f, paint);

		// Trip line and fault badge, in the open part at the bottom of the gauge
		float small = r * 0.12f;
		if (!tripText.isEmpty()) {
			paint.setTypeface(Typeface.DEFAULT);
			paint.setColor(stale ? COLOR_STALE : COLOR_DIM);
			paint.setTextSize(small);
			c.drawText(tripText, cx, cy + r * 0.66f, paint);
		}
		if (!alertText.isEmpty()) {
			paint.setTypeface(Typeface.DEFAULT_BOLD);
			paint.setTextSize(small);
			float bw = paint.measureText(alertText) + 24 * dp;
			float bh = small + 14 * dp;
			float bcy = cy + r * 0.88f;
			rect.set(cx - bw / 2f, bcy - bh / 2f, cx + bw / 2f, bcy + bh / 2f);
			paint.setStyle(Paint.Style.FILL);
			paint.setColor(STATE_COLORS[DANGER]);
			c.drawRoundRect(rect, bh / 2f, bh / 2f, paint);
			paint.setColor(COLOR_BG); // dark text on the red badge
			c.drawText(alertText, cx, bcy + small * 0.35f, paint);
		}
	}

	private void drawTiles(Canvas c, RectF area) {
		int cols = 2;
		int rows = 3;
		float pad = 8 * dp;
		float tw = (area.width() - pad * (cols + 1)) / cols;
		float th = (area.height() - pad * (rows + 1)) / rows;
		if (tw <= 0 || th <= 0) {
			return;
		}
		for (int i = 0; i < TILES; i++) {
			float left = area.left + pad + (i % cols) * (tw + pad);
			float top = area.top + pad + (i / cols) * (th + pad);
			rect.set(left, top, left + tw, top + th);

			paint.setStyle(Paint.Style.FILL);
			paint.setColor(COLOR_TILE);
			c.drawRoundRect(rect, 12 * dp, 12 * dp, paint);

			int color = STATE_COLORS[states[i]];

			// Label
			paint.setTypeface(Typeface.DEFAULT);
			paint.setTextAlign(Paint.Align.LEFT);
			paint.setColor(COLOR_DIM);
			paint.setTextSize(th * 0.17f);
			c.drawText(labels[i], left + 12 * dp, top + th * 0.27f, paint);

			// Value (shrunk to fit if needed)
			float vs = th * 0.42f;
			paint.setTypeface(Typeface.DEFAULT_BOLD);
			paint.setTextSize(vs);
			float mw = paint.measureText(values[i]);
			if (mw > tw * 0.8f) {
				vs *= (tw * 0.8f) / mw;
				paint.setTextSize(vs);
			}
			paint.setTextAlign(Paint.Align.CENTER);
			paint.setColor(stale ? COLOR_STALE : color);
			c.drawText(values[i], left + tw / 2f, top + th * 0.72f, paint);

			// Unit
			paint.setTypeface(Typeface.DEFAULT);
			paint.setTextAlign(Paint.Align.RIGHT);
			paint.setColor(COLOR_DIM);
			paint.setTextSize(th * 0.16f);
			c.drawText(units[i], left + tw - 10 * dp, top + th * 0.92f, paint);

			// Accent bar at the left edge, colored by state
			paint.setStyle(Paint.Style.FILL);
			paint.setColor(color);
			c.drawRect(left, top + 14 * dp, left + 4 * dp, top + th - 14 * dp, paint);
		}
	}

	private static float clamp01(float v) {
		return v < 0f ? 0f : (v > 1f ? 1f : v);
	}
}
