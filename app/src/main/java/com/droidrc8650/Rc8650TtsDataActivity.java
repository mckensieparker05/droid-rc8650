package com.droidrc8650;

import android.app.Activity;
import android.content.Intent;
import android.os.Bundle;
import android.speech.tts.TextToSpeech;

/**
 * Answers the TTS data check (android.speech.tts.engine.CHECK_TTS_DATA).
 * Android's text-to-speech settings ask this before it fills the language
 * list, and it reads the locales from EXTRA_AVAILABLE_VOICES.
 */
public class Rc8650TtsDataActivity extends Activity {

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        String[] locales = new String[]{"eng-usa"};
        Intent result = new Intent();
        result.putExtra(TextToSpeech.Engine.EXTRA_AVAILABLE_VOICES, locales);
        // Hidden constant name; Settings reads this extra by its literal key.
        result.putExtra("uninstallableVoices", locales);
        result.putExtra(TextToSpeech.Engine.EXTRA_VOICE_DATA_ROOT_DIRECTORY,
                Rc8650TtsService.storageDir(this).getAbsolutePath());
        setResult(TextToSpeech.Engine.CHECK_VOICE_DATA_PASS, result);
        finish();
    }
}
