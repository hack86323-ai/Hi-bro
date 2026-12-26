package com.example.hibro;

import android.app.KeyguardManager;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.hardware.camera2.CameraAccessException;
import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CameraManager;
import android.net.Uri;
import android.os.BatteryManager;
import android.provider.AlarmClock;
import android.provider.MediaStore;
import android.provider.Settings;

import org.json.JSONException;
import org.json.JSONObject;

import java.util.Locale;

/** Carries out the "action" that the Python brain asked for. */
final class PhoneActions {

    private PhoneActions() {
    }

    /** Returns the sentence to speak. */
    static String run(Context context, JSONObject result) throws JSONException, CameraAccessException {
        String reply = result.getString("say");
        switch (result.getString("action")) {
            case "battery": {
                BatteryManager battery =
                        (BatteryManager) context.getSystemService(Context.BATTERY_SERVICE);
                return "Battery is at "
                        + battery.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY)
                        + " percent.";
            }
            case "torch":
                return setTorch(context, result.getBoolean("on")) ? reply
                        : "This phone has no torch.";
            case "open_app": {
                String name = result.getString("app");
                Intent app = findApp(context, name);
                return app == null ? "I couldn't find an app called " + name + "."
                        : open(context, app, reply);
            }
            case "open_url":
                return open(context, new Intent(Intent.ACTION_VIEW,
                        Uri.parse(result.getString("url"))), reply);
            case "camera":
                return open(context,
                        new Intent(MediaStore.INTENT_ACTION_STILL_IMAGE_CAMERA), reply);
            case "dial":
                return open(context, new Intent(Intent.ACTION_DIAL,
                        Uri.parse("tel:" + result.getString("number"))), reply);
            case "timer":
                return open(context, new Intent(AlarmClock.ACTION_SET_TIMER)
                        .putExtra(AlarmClock.EXTRA_LENGTH, result.getInt("seconds"))
                        .putExtra(AlarmClock.EXTRA_SKIP_UI, true), reply);
            case "alarm":
                return open(context, new Intent(AlarmClock.ACTION_SET_ALARM)
                        .putExtra(AlarmClock.EXTRA_HOUR, result.getInt("hour"))
                        .putExtra(AlarmClock.EXTRA_MINUTES, result.getInt("minute"))
                        .putExtra(AlarmClock.EXTRA_SKIP_UI, true), reply);
            default:
                return reply;
        }
    }

    private static String open(Context context, Intent intent, String reply) {
        // Android silently blocks a background app from opening screens without this.
        if (!MainActivity.visible && !Settings.canDrawOverlays(context)) {
            return "Please open Hi Bro and allow display over other apps, so I can open things.";
        }
        try {
            context.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
        } catch (RuntimeException e) {
            return "Sorry, no app on this phone can do that.";
        }
        KeyguardManager keyguard =
                (KeyguardManager) context.getSystemService(Context.KEYGUARD_SERVICE);
        return keyguard.isKeyguardLocked() ? reply + " Unlock your phone to see it." : reply;
    }

    private static boolean setTorch(Context context, boolean on) throws CameraAccessException {
        CameraManager cameras = (CameraManager) context.getSystemService(Context.CAMERA_SERVICE);
        for (String id : cameras.getCameraIdList()) {
            Boolean hasFlash = cameras.getCameraCharacteristics(id)
                    .get(CameraCharacteristics.FLASH_INFO_AVAILABLE);
            if (hasFlash != null && hasFlash) {
                cameras.setTorchMode(id, on);
                return true;
            }
        }
        return false;
    }

    private static Intent findApp(Context context, String spoken) {
        String wanted = squash(spoken);
        Intent match = bestMatch(context, wanted);
        if (match == null && wanted.equals("googlepay")) {
            match = bestMatch(context, "gpay");
        }
        return match;
    }

    private static Intent bestMatch(Context context, String wanted) {
        if (wanted.isEmpty()) {
            return null;
        }
        PackageManager packages = context.getPackageManager();
        Intent launchable = new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER);
        String bestPackage = null;
        int bestScore = Integer.MAX_VALUE;
        for (ResolveInfo info : packages.queryIntentActivities(launchable, 0)) {
            String label = squash(info.loadLabel(packages).toString());
            int score;
            if (label.equals(wanted)) {
                score = 0;
            } else if (wanted.length() >= 3 && label.contains(wanted)) {
                score = label.length();
            } else {
                continue;
            }
            if (score < bestScore) {
                bestScore = score;
                bestPackage = info.activityInfo.packageName;
            }
        }
        return bestPackage == null ? null : packages.getLaunchIntentForPackage(bestPackage);
    }

    private static String squash(String name) {
        return name.toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9]", "");
    }
}
