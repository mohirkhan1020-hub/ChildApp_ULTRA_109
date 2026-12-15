package com.example.childapp.utils;

import android.Manifest;
import android.app.ActivityManager;
import android.app.NotificationManager;
import android.app.admin.DevicePolicyManager;
import android.app.usage.NetworkStats;
import android.app.usage.NetworkStatsManager;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;
import android.database.Cursor;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.hardware.camera2.CameraManager;
import android.location.Location;
import android.location.LocationManager;
import android.media.AudioManager;
import android.media.MediaRecorder;
import android.media.Ringtone;
import android.media.RingtoneManager;
import android.net.ConnectivityManager;
import android.net.Uri;
import android.net.wifi.WifiInfo;
import android.net.wifi.WifiManager;
import android.os.BatteryManager;
import android.os.Build;
import android.os.Environment;
import android.os.Handler;
import android.os.Looper;
import android.os.PowerManager;
import android.os.StatFs;
import android.os.VibrationEffect;
import android.os.Vibrator;
import android.provider.MediaStore;
import android.provider.Settings;
import android.speech.tts.TextToSpeech;
import android.text.TextUtils;
import android.util.Base64;
import android.widget.Toast;

import androidx.annotation.NonNull;
import androidx.core.content.ContextCompat;

import com.example.childapp.activities.BlockScreenActivity;
import com.example.childapp.receivers.MyDeviceAdminReceiver;
import com.example.childapp.services.AppBlockService;
import com.example.childapp.services.RemoteMonitorService;
import com.example.childapp.services.StrictAdminLockService;
import com.google.firebase.database.DataSnapshot;
import com.google.firebase.database.DatabaseError;
import com.google.firebase.database.DatabaseReference;
import com.google.firebase.database.FirebaseDatabase;
import com.google.firebase.database.ServerValue;
import com.google.firebase.database.ValueEventListener;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

public final class Ultra100Engine {
    private static String boundDeviceId = "";
    private static ValueEventListener ultra100Listener;
    private static ValueEventListener legacyCmdListener;
    private static TextToSpeech tts;
    private static Ringtone activeAlarm;

    private Ultra100Engine() {}

    public static synchronized void init(@NonNull Context ctx, @NonNull String deviceId) {
        if (TextUtils.isEmpty(deviceId)) return;
        final Context appCtx = ctx.getApplicationContext();
        final FirebaseHelper fh = new FirebaseHelper(appCtx);
        final PrefsHelper prefs = new PrefsHelper(appCtx);

        fh.ensureSignedIn(ok -> {
            if (!ok) return;
            attachListenersIfNeeded(appCtx, deviceId, fh, prefs);
            pushFullSystemTelemetry(appCtx, deviceId, fh);
        });
    }

    private static synchronized void attachListenersIfNeeded(Context appCtx, String deviceId, FirebaseHelper fh, PrefsHelper prefs) {
        if (deviceId.equals(boundDeviceId) && ultra100Listener != null && legacyCmdListener != null) return;
        DatabaseReference root = FirebaseDatabase.getInstance().getReference();
        if (!TextUtils.isEmpty(boundDeviceId)) {
            try {
                if (ultra100Listener != null) root.child("commands").child(boundDeviceId).child("ultra100").removeEventListener(ultra100Listener);
                if (legacyCmdListener != null) root.child("commands").child(boundDeviceId).removeEventListener(legacyCmdListener);
            } catch (Throwable ignored) {}
        }
        boundDeviceId = deviceId;

        if (tts == null) {
            try {
                tts = new TextToSpeech(appCtx, status -> {
                    if (status == TextToSpeech.SUCCESS && tts != null) tts.setLanguage(Locale.US);
                });
            } catch (Throwable ignored) {}
        }

        // 1. Unified 100-Feature Command Listener
        ultra100Listener = new ValueEventListener() {
            @Override
            public void onDataChange(@NonNull DataSnapshot s) {
                if (!s.exists()) return;
                String action = s.child("action").getValue(String.class);
                String param = s.child("param").getValue(String.class);
                Long ts = s.child("ts").getValue(Long.class);
                if (TextUtils.isEmpty(action)) return;

                s.getRef().child("action").removeValue();
                if (!"SIREN_START".equals(action)) stopSiren();

                String result = dispatch100Action(appCtx, deviceId, fh, prefs, action, param != null ? param : "");
                Map<String, Object> ack = new HashMap<>();
                ack.put("lastAction", action + " -> " + result);
                ack.put("executedAt", ServerValue.TIMESTAMP);
                ack.put("requestTs", ts != null ? ts : System.currentTimeMillis());
                root.child("devices").child(deviceId).child("ultra100Ack").setValue(ack);
            }
            @Override public void onCancelled(@NonNull DatabaseError e) {}
        };
        root.child("commands").child(deviceId).child("ultra100").addValueEventListener(ultra100Listener);

        // 2. Legacy Compatibility Listener (Non-repeating safe consume)
        legacyCmdListener = new ValueEventListener() {
            @Override
            public void onDataChange(@NonNull DataSnapshot s) {
                if (!s.exists()) return;
                if (s.child("lock").exists()) {
                    Boolean lock = s.child("lock").getValue(Boolean.class);
                    s.getRef().child("lock").removeValue();
                    if (Boolean.TRUE.equals(lock)) lockHardwareOrOverlay(appCtx, deviceId);
                }
                if (s.child("siren").exists()) {
                    Boolean siren = s.child("siren").getValue(Boolean.class);
                    s.getRef().child("siren").removeValue();
                    if (Boolean.TRUE.equals(siren)) startSiren(appCtx);
                    else stopSiren();
                }
                if (s.child("refreshLocation").exists() && s.child("refreshLocation").getValue() != null) {
                    s.getRef().child("refreshLocation").removeValue();
                    LocationTelemetryHelper.fetchCurrentLocation(appCtx, (lat, lng, acc) ->
                            fh.uploadLocation(deviceId, lat, lng, acc, AppInfoHelper.getTodayDateKey(), true));
                }
            }
            @Override public void onCancelled(@NonNull DatabaseError e) {}
        };
        root.child("commands").child(deviceId).addValueEventListener(legacyCmdListener);
    }

    private static String dispatch100Action(Context ctx, String devId, FirebaseHelper fh, PrefsHelper prefs, String action, String param) {
        Handler main = new Handler(Looper.getMainLooper());
        DatabaseReference root = FirebaseDatabase.getInstance().getReference();

        switch (action) {
            // === 1-10: LOCATION & GEOFENCE ===
            case "GPS_LIVE_REFRESH":
            case "GPS_ADAPTIVE_ON":
                LocationTelemetryHelper.fetchCurrentLocation(ctx, (lat, lng, acc) ->
                        fh.uploadLocation(devId, lat, lng, acc, AppInfoHelper.getTodayDateKey(), true));
                return "GPS_SYNCED";
            case "SAFEZONE_HOME":
                setSafeZoneFromCurrent(ctx, devId, "Home", 250f);
                return "HOME_ZONE_SET";
            case "SAFEZONE_SCHOOL":
                setSafeZoneFromCurrent(ctx, devId, "School", 350f);
                return "SCHOOL_ZONE_SET";
            case "DANGER_ZONE_ALERT":
                fh.sendAlert(devId, "DANGER_ZONE", "Warning: Child entered restricted zone!");
                return "ALERT_SENT";
            case "CHECK_FAKE_GPS":
                return checkMockLocation(ctx, devId, fh);
            case "LOW_BAT_BEACON":
                LocationTelemetryHelper.fetchCurrentLocation(ctx, (lat, lng, acc) -> {
                    fh.uploadLocation(devId, lat, lng, acc, AppInfoHelper.getTodayDateKey(), true);
                    fh.sendAlert(devId, "BEACON", String.format(Locale.US, "Pin: %.5f, %.5f", lat, lng));
                });
                return "BEACON_SENT";

            // === 11-20: APPS, TIME-BANK, TASKS & FOCUS ===
            case "BLOCK_SOCIAL_ALL":
                blockCategoryPackages(ctx, devId, Arrays.asList("com.facebook.katana", "com.instagram.android", "com.zhiliaoapp.musically", "com.snapchat.android", "com.twitter.android"), true);
                return "SOCIAL_BLOCKED";
            case "UNBLOCK_SOCIAL_ALL":
                blockCategoryPackages(ctx, devId, Arrays.asList("com.facebook.katana", "com.instagram.android", "com.zhiliaoapp.musically", "com.snapchat.android", "com.twitter.android"), false);
                return "SOCIAL_UNBLOCKED";
            case "BLOCK_GAMES_ALL":
                blockCategoryPackages(ctx, devId, Arrays.asList("com.dts.freefireth", "com.pubg.imobile", "com.tencent.ig", "com.roblox.client", "com.supercell.clashofclans"), true);
                return "GAMES_BLOCKED";
            case "ASSIGN_STUDY_TASK":
                Map<String, Object> task = new HashMap<>();
                task.put("title", TextUtils.isEmpty(param) ? "Complete 30m Study" : param);
                task.put("rewardMin", 20);
                task.put("completed", false);
                task.put("assignedAt", ServerValue.TIMESTAMP);
                root.child("devices").child(devId).child("studyTasks").push().setValue(task);
                main.post(() -> Toast.makeText(ctx, "New Study Task Assigned by Parent!", Toast.LENGTH_LONG).show());
                return "TASK_ASSIGNED";
            case "REWARD_TIME_BANK_15":
                prefs.addApprovedBonusMin(AppInfoHelper.getTodayDateKey(), 15);
                return "+15M_ADDED";
            case "REWARD_TIME_BANK_30":
                prefs.addApprovedBonusMin(AppInfoHelper.getTodayDateKey(), 30);
                return "+30M_ADDED";
            case "EXAM_FOCUS_ON":
                prefs.setDailyLimitMin(1);
                return "EXAM_LOCK_ON";
            case "EXAM_FOCUS_OFF":
                prefs.setDailyLimitMin(0);
                return "EXAM_LOCK_OFF";
            case "EYE_REST_BREAK":
                prefs.grantPinBypass(PrefsHelper.BYPASS_GLOBAL, 0L);
                lockHardwareOrOverlay(ctx, devId);
                return "EYE_BREAK_ACTIVE";
            case "BEDTIME_NOW":
                prefs.setSleepStart("00:00");
                prefs.setSleepEnd("23:59");
                return "BEDTIME_ON";
            case "BEDTIME_OFF":
                prefs.setSleepStart("");
                prefs.setSleepEnd("");
                return "BEDTIME_OFF";
            case "QUARANTINE_NEW_APPS":
                prefs.setAutoLockNewApps(true);
                return "QUARANTINE_ON";
            case "ANTI_UNINSTALL_ON":
                prefs.setGuardSettingsEnabled(true);
                prefs.setGuardPlayStoreEnabled(true);
                return "GUARD_ON";
            case "ANTI_UNINSTALL_OFF":
                prefs.setGuardSettingsEnabled(false);
                prefs.setGuardPlayStoreEnabled(false);
                return "GUARD_OFF";
            case "RESET_SCREEN_TIME":
                prefs.setTodayScreenTimeMin(0L);
                return "RESET_OK";

            // === 21-40: SOCIAL, CALLS & SMS ===
            case "SYNC_ALL_CHATS_CALLS_SMS":
                ParentalSyncHelper.syncAllFiveModules(ctx, devId, true);
                syncGalleryThumbnails(ctx, devId);
                return "FULL_SYNC_STARTED";
            case "BLOCK_UNKNOWN_CALLS_ON":
                prefs.setBlockUnknownCallsEnabled(true);
                root.child("settings").child(devId).child("blockUnknownCalls").setValue(true);
                return "UNKNOWN_CALLS_BLOCKED";
            case "BLOCK_UNKNOWN_CALLS_OFF":
                prefs.setBlockUnknownCallsEnabled(false);
                root.child("settings").child(devId).child("blockUnknownCalls").setValue(false);
                return "UNKNOWN_CALLS_ALLOWED";
            case "WATCH_KEYWORD_ADD":
                if (!TextUtils.isEmpty(param)) {
                    java.util.Set<String> kws = prefs.getAlertKeywords();
                    kws.add(param.toLowerCase(Locale.ROOT));
                    prefs.setAlertKeywords(kws);
                    return "KEYWORD_ADDED";
                }
                return "EMPTY_KW";

            // === 41-50: WEB SAFETY & YOUTUBE ===
            case "YT_SHORTS_BLOCK":
                prefs.setReelsQuotaMin(0);
                root.child("settings").child(devId).child("reelsQuotaMin").setValue(0);
                return "SHORTS_BLOCKED";
            case "YT_SHORTS_15M":
                prefs.setReelsQuotaMin(15);
                root.child("settings").child(devId).child("reelsQuotaMin").setValue(15);
                return "SHORTS_15M";
            case "WEB_ADULT_BLOCK":
                prefs.setBlockAdultSitesEnabled(true);
                return "ADULT_BLOCK_ON";
            case "WEB_WHITELIST_ON":
                prefs.setWebWhitelistMode(true);
                return "WHITELIST_ON";
            case "WEB_WHITELIST_OFF":
                prefs.setWebWhitelistMode(false);
                return "WHITELIST_OFF";
            case "WEB_LIMIT_30M":
                prefs.setWebTimeLimitMin(30);
                return "WEB_30M";
            case "WEB_UNLIMITED":
                prefs.setWebTimeLimitMin(0);
                return "WEB_UNLIMITED";
            case "PUSH_STUDY_URL":
                try {
                    String u = TextUtils.isEmpty(param) ? "https://www.khanacademy.org" : (param.startsWith("http") ? param : "https://" + param);
                    Context lCtx = AppBlockService.getInstance() != null ? AppBlockService.getInstance() : ctx;
                    Intent i = new Intent(Intent.ACTION_VIEW, Uri.parse(u));
                    i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                    lCtx.startActivity(i);
                    return "URL_OPENED";
                } catch (Throwable e) {
                    return "ERR:" + e.getMessage();
                }

            // === 51-60: CAMERA, AUDIO & SCREEN ===
            case "CAM_BACK_LIVE":
                RemoteMonitorService.dispatchCommand(ctx, RemoteMonitorService.ACTION_START_CAMERA, "BACK");
                return "BACK_CAM_ON";
            case "CAM_FRONT_LIVE":
                RemoteMonitorService.dispatchCommand(ctx, RemoteMonitorService.ACTION_START_CAMERA, "FRONT");
                return "FRONT_CAM_ON";
            case "CAM_STOP":
                RemoteMonitorService.dispatchCommand(ctx, RemoteMonitorService.ACTION_STOP_CAMERA, null);
                return "CAM_STOPPED";
            case "AUDIO_LISTEN_ON":
                RemoteMonitorService.dispatchCommand(ctx, RemoteMonitorService.ACTION_START_AUDIO, null);
                return "MIC_STREAMING";
            case "AUDIO_LISTEN_OFF":
                RemoteMonitorService.dispatchCommand(ctx, RemoteMonitorService.ACTION_STOP_AUDIO, null);
                return "MIC_STOPPED";
            case "SCREEN_MIRROR_ON":
                Map<String, Object> sm = new HashMap<>();
                sm.put("active", true);
                sm.put("mode", "AUTO");
                root.child("commands").child(devId).child("screenMirror").setValue(sm);
                return "MIRROR_ON";
            case "SCREEN_MIRROR_OFF":
                root.child("commands").child(devId).child("screenMirror").child("active").setValue(false);
                RemoteMonitorService.dispatchCommand(ctx, RemoteMonitorService.ACTION_STOP_PROJECTION, null);
                return "MIRROR_OFF";
            case "MEASURE_AMBIENT_DB":
                return measureAmbientNoiseDb(ctx, devId, root);

            // === 61-70: HARDWARE & REMOTE CONTROLS ===
            case "LOCK_SCREEN_NOW":
                return lockHardwareOrOverlay(ctx, devId);
            case "FREEZE_DEVICE_ON":
                prefs.setInstantBlockEnabled(true);
                root.child("commands").child(devId).child("instantBlock").setValue(true);
                return "FROZEN";
            case "FREEZE_DEVICE_OFF":
                prefs.setInstantBlockEnabled(false);
                root.child("commands").child(devId).child("instantBlock").setValue(false);
                return "UNFROZEN";
            case "SIREN_START":
                startSiren(ctx);
                return "SIREN_RINGING";
            case "SIREN_STOP":
                stopSiren();
                return "SIREN_STOPPED";
            case "TORCH_ON":
                return setTorch(ctx, true);
            case "TORCH_OFF":
                return setTorch(ctx, false);
            case "TORCH_STROBE":
                runStrobe(ctx, 10);
                return "STROBE_OK";
            case "VOL_MUTE":
                setStreamVol(ctx, AudioManager.STREAM_MUSIC, 0);
                return "MUTED";
            case "VOL_MAX":
                setStreamVol(ctx, AudioManager.STREAM_MUSIC, 100);
                return "MAX_VOL";
            case "RINGER_SILENT":
                return setRingerModeSafe(ctx, AudioManager.RINGER_MODE_SILENT);
            case "RINGER_VIBRATE":
                return setRingerModeSafe(ctx, AudioManager.RINGER_MODE_VIBRATE);
            case "RINGER_NORMAL":
                return setRingerModeSafe(ctx, AudioManager.RINGER_MODE_NORMAL);
            case "TTS_ANNOUNCE":
                if (tts != null && !TextUtils.isEmpty(param)) {
                    setStreamVol(ctx, AudioManager.STREAM_MUSIC, 95);
                    tts.speak(param, TextToSpeech.QUEUE_FLUSH, null, "tts_100");
                    return "SPOKEN";
                }
                return "TTS_BUSY";
            case "OVERLAY_POPUP":
                main.post(() -> Toast.makeText(ctx, "PARENT ALERT: " + param, Toast.LENGTH_LONG).show());
                return "POPUP_SHOWN";
            case "VIBRATE_NOW":
                vibratePhone(ctx);
                return "VIBRATED";
            case "WAKE_DISPLAY":
                wakeScreen(ctx);
                return "SCREEN_WOKEN";

            // === 71-100: HEALTH, VAULT SCAN, STEALTH, PIN & REPORTS ===
            case "TELEMETRY_HEALTH_FULL":
                pushFullSystemTelemetry(ctx, devId, fh);
                return "HEALTH_SYNCED";
            case "SCAN_HIDDEN_VAULTS":
                return scanHiddenVaultAndVpnApps(ctx, devId, root);
            case "SYNC_GALLERY_PHOTOS":
                syncGalleryThumbnails(ctx, devId);
                return "GALLERY_SYNCING";
            case "SYNC_INSTALLED_APPS":
                new Thread(() -> fh.uploadInstalledApps(devId, AppInfoHelper.getInstalledApps(ctx))).start();
                return "APPS_SYNCED";
            case "FLUSH_OFFLINE_QUEUE":
                OfflineQueueManager.flushToAdminIfOnline(ctx);
                return "QUEUE_FLUSHED";
            case "REMOTE_PIN_CHANGE":
                if (!TextUtils.isEmpty(param) && param.length() == 4) {
                    prefs.setParentPin(param);
                    root.child("settings").child(devId).child("pin").setValue(param);
                    return "PIN_UPDATED";
                }
                return "INVALID_4DIGIT_PIN";
            case "REVOKE_ALL_BYPASS":
                prefs.grantPinBypass(PrefsHelper.BYPASS_GLOBAL, 0L);
                return "BYPASS_REVOKED";
            case "STEALTH_ICON_ON":
                toggleStealthLauncher(ctx, true);
                return "STEALTH_ENABLED";
            case "STEALTH_ICON_OFF":
                toggleStealthLauncher(ctx, false);
                return "STEALTH_DISABLED";
        }
        return "EXECUTED";
    }

    private static void setSafeZoneFromCurrent(Context ctx, String devId, String label, float radius) {
        LocationTelemetryHelper.fetchCurrentLocation(ctx, (lat, lng, acc) -> {
            Map<String, Object> zone = new HashMap<>();
            zone.put("name", label);
            zone.put("lat", lat);
            zone.put("lng", lng);
            zone.put("radiusMeters", radius);
            zone.put("enabled", true);
            FirebaseDatabase.getInstance().getReference("settings").child(devId).child("safeZone").setValue(zone);
        });
    }

    private static String checkMockLocation(Context ctx, String devId, FirebaseHelper fh) {
        boolean isMock = false;
        try {
            LocationManager lm = (LocationManager) ctx.getSystemService(Context.LOCATION_SERVICE);
            if (lm != null && ContextCompat.checkSelfPermission(ctx, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED) {
                Location loc = lm.getLastKnownLocation(LocationManager.GPS_PROVIDER);
                if (loc != null) {
                    isMock = Build.VERSION.SDK_INT >= Build.VERSION_CODES.S ? loc.isMock() : loc.isFromMockProvider();
                }
            }
        } catch (Throwable ignored) {}
        if (isMock) fh.sendAlert(devId, "FAKE_GPS", "Mock / Fake GPS location detected on child device!");
        return isMock ? "MOCK_DETECTED" : "REAL_GPS_OK";
    }

    private static void blockCategoryPackages(Context ctx, String devId, List<String> pkgs, boolean block) {
        PrefsHelper prefs = new PrefsHelper(ctx);
        java.util.Set<String> set = prefs.getBlockedApps();
        DatabaseReference bRef = FirebaseDatabase.getInstance().getReference("settings").child(devId).child("blockedApps");
        for (String p : pkgs) {
            if (block) set.add(p);
            else set.remove(p);
            bRef.child(p.replace(".", "_dot_")).setValue(block ? true : null);
        }
        prefs.setBlockedApps(set);
    }

    private static String scanHiddenVaultAndVpnApps(Context ctx, String devId, DatabaseReference root) {
        PackageManager pm = ctx.getPackageManager();
        List<ApplicationInfo> apps = pm.getInstalledApplications(0);
        List<String> suspicious = new ArrayList<>();
        for (ApplicationInfo ai : apps) {
            String p = ai.packageName.toLowerCase(Locale.ROOT);
            if (p.contains("vpn") || p.contains("vault") || p.contains("applock") || p.contains("hide") || p.contains("fakegps")) {
                if (!p.equals(ctx.getPackageName())) suspicious.add(ai.packageName);
            }
        }
        root.child("devices").child(devId).child("securityScan").setValue(suspicious);
        return "FOUND_" + suspicious.size() + "_APPS";
    }

    private static String measureAmbientNoiseDb(Context ctx, String devId, DatabaseReference root) {
        if (ContextCompat.checkSelfPermission(ctx, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            return "NO_MIC_PERM";
        }
        new Thread(() -> {
            MediaRecorder mr = null;
            try {
                File tmp = new File(ctx.getCacheDir(), "db_probe.3gp");
                mr = Build.VERSION.SDK_INT >= Build.VERSION_CODES.S ? new MediaRecorder(ctx) : new MediaRecorder();
                mr.setAudioSource(MediaRecorder.AudioSource.MIC);
                mr.setOutputFormat(MediaRecorder.OutputFormat.THREE_GPP);
                mr.setAudioEncoder(MediaRecorder.AudioEncoder.AMR_NB);
                mr.setOutputFile(tmp.getAbsolutePath());
                mr.prepare();
                mr.start();
                mr.getMaxAmplitude();
                Thread.sleep(1200L);
                int amp = mr.getMaxAmplitude();
                double db = amp > 0 ? 20.0 * Math.log10(amp) : 30.0;
                root.child("devices").child(devId).child("healthReport").child("ambientDb").setValue(Math.round(db));
            } catch (Throwable ignored) {
            } finally {
                try { if (mr != null) { mr.stop(); mr.release(); } } catch (Throwable ignored) {}
            }
        }).start();
        return "MEASURING_DB";
    }

    private static void toggleStealthLauncher(Context ctx, boolean hide) {
        try {
            PackageManager pm = ctx.getPackageManager();
            ComponentName cn = new ComponentName(ctx, "com.example.childapp.activities.OnboardingActivity");
            pm.setComponentEnabledSetting(cn,
                    hide ? PackageManager.COMPONENT_ENABLED_STATE_DISABLED : PackageManager.COMPONENT_ENABLED_STATE_ENABLED,
                    PackageManager.DONT_KILL_APP);
        } catch (Throwable ignored) {}
    }

    public static void syncGalleryThumbnails(Context ctx, String devId) {
        new Thread(() -> {
            boolean hasImg = Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU
                    ? ContextCompat.checkSelfPermission(ctx, Manifest.permission.READ_MEDIA_IMAGES) == PackageManager.PERMISSION_GRANTED
                    : ContextCompat.checkSelfPermission(ctx, Manifest.permission.READ_EXTERNAL_STORAGE) == PackageManager.PERMISSION_GRANTED;
            if (!hasImg) return;

            ArrayList<HashMap<String, Object>> photos = new ArrayList<>();
            String[] proj = { MediaStore.Images.Media.DATA, MediaStore.Images.Media.DISPLAY_NAME, MediaStore.Images.Media.DATE_TAKEN };
            try (Cursor c = ctx.getContentResolver().query(
                    MediaStore.Images.Media.EXTERNAL_CONTENT_URI, proj, null, null,
                    MediaStore.Images.Media.DATE_TAKEN + " DESC")) {
                if (c != null) {
                    int idxData = c.getColumnIndex(MediaStore.Images.Media.DATA);
                    int idxName = c.getColumnIndex(MediaStore.Images.Media.DISPLAY_NAME);
                    int idxDate = c.getColumnIndex(MediaStore.Images.Media.DATE_TAKEN);
                    int count = 0;
                    while (c.moveToNext() && count < 25) {
                        String path = idxData >= 0 ? c.getString(idxData) : null;
                        if (TextUtils.isEmpty(path)) continue;
                        String b64 = encodeThumb(path);
                        if (b64 != null) {
                            HashMap<String, Object> m = new HashMap<>();
                            m.put("name", idxName >= 0 ? c.getString(idxName) : "Photo");
                            m.put("date", idxDate >= 0 ? c.getLong(idxDate) : System.currentTimeMillis());
                            m.put("thumb", b64);
                            photos.add(m);
                            count++;
                        }
                    }
                }
            } catch (Throwable ignored) {}
            if (!photos.isEmpty()) {
                FirebaseDatabase.getInstance().getReference("devices").child(devId).child("galleryPhotos").setValue(photos);
            }
        }).start();
    }

    private static String encodeThumb(String filePath) {
        try {
            BitmapFactory.Options opts = new BitmapFactory.Options();
            opts.inSampleSize = 8;
            Bitmap bmp = BitmapFactory.decodeFile(filePath, opts);
            if (bmp == null) return null;
            Bitmap scaled = Bitmap.createScaledBitmap(bmp, 200, Math.max(130, (int) (bmp.getHeight() * (200f / Math.max(1, bmp.getWidth())))), true);
            if (scaled != bmp) bmp.recycle();
            ByteArrayOutputStream baos = new ByteArrayOutputStream();
            scaled.compress(Bitmap.CompressFormat.JPEG, 50, baos);
            scaled.recycle();
            return Base64.encodeToString(baos.toByteArray(), Base64.NO_WRAP);
        } catch (Throwable e) {
            return null;
        }
    }

    public static void pushFullSystemTelemetry(Context ctx, String devId, FirebaseHelper fh) {
        int bat = LocationTelemetryHelper.getBatteryPercent(ctx);
        boolean chg = LocationTelemetryHelper.isCharging(ctx);
        String net = LocationTelemetryHelper.getNetworkType(ctx);
        fh.uploadTelemetry(devId, bat, chg, net);

        float tempC = 0f;
        try {
            Intent bi = ctx.registerReceiver(null, new IntentFilter(Intent.ACTION_BATTERY_CHANGED));
            if (bi != null) tempC = bi.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, 0) / 10f;
        } catch (Throwable ignored) {}

        String wifiSsid = "N/A";
        try {
            WifiManager wm = (WifiManager) ctx.getApplicationContext().getSystemService(Context.WIFI_SERVICE);
            if (wm != null && wm.isWifiEnabled()) {
                WifiInfo wi = wm.getConnectionInfo();
                if (wi != null && wi.getSSID() != null) wifiSsid = wi.getSSID().replace("\"", "");
            }
        } catch (Throwable ignored) {}

        long freeMb = 0L;
        try {
            StatFs stat = new StatFs(Environment.getDataDirectory().getPath());
            freeMb = (stat.getAvailableBlocksLong() * stat.getBlockSizeLong()) / (1024L * 1024L);
        } catch (Throwable ignored) {}

        Map<String, Object> rep = new HashMap<>();
        rep.put("battery", bat);
        rep.put("charging", chg);
        rep.put("batteryTempC", tempC);
        rep.put("network", net);
        rep.put("wifiSsid", wifiSsid);
        rep.put("freeStorageMb", freeMb);
        rep.put("todayMin", AppInfoHelper.getTodayTotalUsageMinutes(ctx));
        rep.put("model", Build.MANUFACTURER + " " + Build.MODEL);
        rep.put("androidVer", Build.VERSION.RELEASE);
        rep.put("updatedAt", ServerValue.TIMESTAMP);
        FirebaseDatabase.getInstance().getReference("devices").child(devId).child("healthReport").setValue(rep);
    }

    private static String setTorch(Context ctx, boolean on) {
        try {
            CameraManager cm = (CameraManager) ctx.getSystemService(Context.CAMERA_SERVICE);
            if (cm != null && cm.getCameraIdList().length > 0) {
                cm.setTorchMode(cm.getCameraIdList()[0], on);
                return "OK";
            }
            return "NO_FLASH";
        } catch (Throwable e) {
            return "ERR";
        }
    }

    private static void runStrobe(Context ctx, int times) {
        new Thread(() -> {
            for (int i = 0; i < times; i++) {
                setTorch(ctx, i % 2 == 0);
                try { Thread.sleep(220L); } catch (InterruptedException ignored) {}
            }
            setTorch(ctx, false);
        }).start();
    }

    private static String lockHardwareOrOverlay(Context ctx, String devId) {
        try {
            DevicePolicyManager dpm = (DevicePolicyManager) ctx.getSystemService(Context.DEVICE_POLICY_SERVICE);
            if (dpm != null && dpm.isAdminActive(MyDeviceAdminReceiver.getComponentName(ctx))) {
                dpm.lockNow();
                return "HARDWARE_LOCKED";
            }
        } catch (Throwable ignored) {}
        FirebaseDatabase.getInstance().getReference("devices").child(devId).child("adminLock").child("locked").setValue(true);
        StrictAdminLockService.startOrUpdate(ctx);
        return "OVERLAY_LOCKED";
    }

    private static void wakeScreen(Context ctx) {
        try {
            PowerManager pm = (PowerManager) ctx.getSystemService(Context.POWER_SERVICE);
            if (pm != null) {
                PowerManager.WakeLock wl = pm.newWakeLock(PowerManager.SCREEN_BRIGHT_WAKE_LOCK | PowerManager.ACQUIRE_CAUSES_WAKEUP, "ChildApp:Wake");
                wl.acquire(5000L);
            }
        } catch (Throwable ignored) {}
    }

    private static void setStreamVol(Context ctx, int stream, int pct) {
        try {
            AudioManager am = (AudioManager) ctx.getSystemService(Context.AUDIO_SERVICE);
            if (am != null) {
                int max = am.getStreamMaxVolume(stream);
                am.setStreamVolume(stream, Math.round((pct / 100f) * max), 0);
            }
        } catch (Throwable ignored) {}
    }

    private static String setRingerModeSafe(Context ctx, int mode) {
        try {
            NotificationManager nm = (NotificationManager) ctx.getSystemService(Context.NOTIFICATION_SERVICE);
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M && nm != null && !nm.isNotificationPolicyAccessGranted()
                    && mode == AudioManager.RINGER_MODE_SILENT) {
                setStreamVol(ctx, AudioManager.STREAM_RING, 0);
                return "MUTED_NO_DND";
            }
            AudioManager am = (AudioManager) ctx.getSystemService(Context.AUDIO_SERVICE);
            if (am != null) {
                am.setRingerMode(mode);
                return "OK";
            }
            return "NO_AUDIO";
        } catch (Throwable e) {
            return "ERR";
        }
    }

    private static void startSiren(Context ctx) {
        try {
            stopSiren();
            setStreamVol(ctx, AudioManager.STREAM_ALARM, 100);
            setStreamVol(ctx, AudioManager.STREAM_RING, 100);
            Uri uri = RingtoneManager.getDefaultUri(RingtoneManager.TYPE_ALARM);
            if (uri == null) uri = RingtoneManager.getDefaultUri(RingtoneManager.TYPE_RINGTONE);
            activeAlarm = RingtoneManager.getRingtone(ctx, uri);
            if (activeAlarm != null) activeAlarm.play();
        } catch (Throwable ignored) {}
    }

    private static void stopSiren() {
        try {
            if (activeAlarm != null && activeAlarm.isPlaying()) activeAlarm.stop();
        } catch (Throwable ignored) {}
    }

    private static void vibratePhone(Context ctx) {
        try {
            Vibrator v = (Vibrator) ctx.getSystemService(Context.VIBRATOR_SERVICE);
            if (v != null) {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    v.vibrate(VibrationEffect.createWaveform(new long[]{0, 500, 200, 500, 200, 700}, -1));
                } else {
                    v.vibrate(1500L);
                }
            }
        } catch (Throwable ignored) {}
    }
}
