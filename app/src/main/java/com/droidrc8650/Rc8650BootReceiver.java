package com.droidrc8650;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.util.Log;

/**
 * Runs at phone start, before the first unlock. It makes sure the
 * device-protected folder exists so the TTS engine can read the firmware and
 * the saved settings on the lock screen.
 */
public class Rc8650BootReceiver extends BroadcastReceiver {

    private static final String TAG = "Rc8650Boot";

    @Override
    public void onReceive(Context context, Intent intent) {
        String action = intent == null ? null : intent.getAction();
        Rc8650TtsService.storageDir(context);
        Log.i(TAG, "Boot event " + action + ": storage ready");
    }
}
