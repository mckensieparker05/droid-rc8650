package com.droidrc8650.ttsclient;

import android.app.Activity;
import android.os.Bundle;
import android.speech.tts.TextToSpeech;
import android.speech.tts.UtteranceProgressListener;
import android.util.Log;

import java.io.File;
import java.util.Locale;
import java.util.Set;

/** Throwaway client: speaks or writes a file with Android's TextToSpeech API. */
public class TtsClientActivity extends Activity {
    private static final String TAG = "TtsClient";
    private TextToSpeech tts;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        Log.i(TAG, "Creating TextToSpeech");
        tts = new TextToSpeech(this, new TextToSpeech.OnInitListener() {
            @Override
            public void onInit(int status) {
                Log.i(TAG, "onInit status=" + status
                        + " engine=" + tts.getDefaultEngine());
                if (status != TextToSpeech.SUCCESS) return;
                int lang = tts.setLanguage(Locale.US);
                Set<android.speech.tts.Voice> voices = tts.getVoices();
                Log.i(TAG, "setLanguage=" + lang + " voices="
                        + (voices == null ? -1 : voices.size()));
                String want = getIntent() == null ? null
                        : getIntent().getStringExtra("voice");
                if (voices != null && want != null) {
                    for (android.speech.tts.Voice v : voices) {
                        if (want.equals(v.getName())) {
                            Log.i(TAG, "setVoice " + want + " -> " + tts.setVoice(v));
                            break;
                        }
                    }
                }
                float rate = getIntent() == null ? 1.0f
                        : getIntent().getFloatExtra("rate", 1.0f);
                float pitch = getIntent() == null ? 1.0f
                        : getIntent().getFloatExtra("pitch", 1.0f);
                Log.i(TAG, "setSpeechRate -> " + tts.setSpeechRate(rate)
                        + " setPitch -> " + tts.setPitch(pitch));
                tts.setOnUtteranceProgressListener(new UtteranceProgressListener() {
                    @Override
                    public void onStart(String utteranceId) {
                        Log.i(TAG, "onStart " + utteranceId);
                    }

                    @Override
                    public void onDone(String utteranceId) {
                        Log.i(TAG, "onDone " + utteranceId);
                    }

                    @Override
                    public void onError(String utteranceId) {
                        Log.i(TAG, "onError " + utteranceId);
                    }
                });
                String text = getIntent() == null ? null
                        : getIntent().getStringExtra("text");
                if (text == null || text.isEmpty())
                    text = "Hello from the Android text to speech test.";
                String out = getIntent() == null ? null
                        : getIntent().getStringExtra("file");
                if (out != null) {
                    File f = new File(getExternalFilesDir(null), out);
                    int r = tts.synthesizeToFile(
                            text, null, f, "utterance-1");
                    Log.i(TAG, "synthesizeToFile " + f + " result=" + r);
                } else {
                    int r = tts.speak(text,
                            TextToSpeech.QUEUE_FLUSH, null, "utterance-1");
                    Log.i(TAG, "speak result=" + r);
                }
            }
        });
    }
}
