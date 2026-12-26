package com.droidrc8650;

import android.app.Activity;
import android.content.Intent;
import android.graphics.Typeface;
import android.media.AudioAttributes;
import android.media.AudioFormat;
import android.media.AudioTrack;
import android.net.Uri;
import android.os.Bundle;
import android.text.InputType;
import android.view.View;
import android.view.ViewGroup;
import android.widget.AdapterView;
import android.widget.ArrayAdapter;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.CompoundButton;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.SeekBar;
import android.widget.Spinner;
import android.widget.TextView;
import android.widget.Toast;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.zip.GZIPInputStream;

public class MainActivity extends Activity {

    private static final int REQ_PICK = 1;
    private static final int SMOOTH_OUT_RATE = 10017;
    private static final int STAGE_OUT_RATE = 48000;
    private static final int CHUNK = 2048;

    // Output filter corners and resampling modes, as in the NVDA add-on.
    private static final int[] FILTER_HZ = {0, 2000, 2500, 3000, 3800, 4800};
    private static final String[] FILTER_LABELS = {
            "Off (no output filter)", "Muffled (2 kHz)", "Warm (2.5 kHz)",
            "Datasheet (3 kHz)", "Bright (3.8 kHz)", "Widest (4.8 kHz)"};
    private static final String[] RESAMPLING_KEYS = {"smooth", "staircase", "bookport"};
    private static final String[] RESAMPLING_LABELS = {
            "Smooth (10 kHz, no D/A images)",
            "D/A staircase (48 kHz, images kept)",
            "BookPort (staircase, images at 10.49 kHz, gentle 5 kHz filter)"};
    private static final String[] TONE_LABELS = {"Bass (0)", "Normal (1)", "Treble (2)"};
    // Chip punctuation modes: 1 = all punctuation except CR, LF and space;
    // 2 = some symbols; 3 = none.  The chip's mode 0 ("All") also reads the
    // word "space" for every space, so it is never used.
    private static final String[] PUNC_LABELS = {"All punctuation", "Some symbols", "None"};

    private native long nativeOpen(byte[] srec);
    private native void nativeClose(long h);
    private native String nativeInfo(long h);
    private native int nativeVoiceCount(long h);
    private native String nativeVoiceName(long h, int i);
    private native int nativeSpeedMax(long h);
    private native int nativeFormantMax(long h);
    private native int nativeDefaultSpeed(long h);
    private native int nativeVoiceFormant(long h, int i);
    private native int nativeVoiceParam(long h, int i, int field);
    private native void nativeSetStage(long h, int mode, int filterHz);
    private native void nativeSetParams(long h, int[] params);
    private native void nativeSay(long h, String text, int voice, int speed, int formant);
    private native int nativeRead(long h, short[] buf);
    private native void nativeStop(long h);

    private final Object lock = new Object();
    private long engine = 0;
    private Thread speakThread;
    private volatile boolean stopRequested = false;

    private EditText input;
    private Button loadBtn;
    private Button speakBtn;
    private Button stopBtn;
    private Spinner voiceSpinner;
    private SeekBar speedBar;
    private SeekBar formantBar;
    private ParamSlider pitchRow;
    private ParamSlider volumeRow;
    private ParamSlider articRow;
    private ParamSlider exprRow;
    private ParamSlider reverbRow;
    private ParamSlider delayRow;
    private Spinner toneSpinner;
    private Spinner punctuationSpinner;
    private CheckBox numbersBox;
    private CheckBox leadingZerosBox;
    private CheckBox yearsBox;
    private Spinner filterSpinner;
    private Spinner resamplingSpinner;
    private TextView speedLabel;
    private TextView formantLabel;
    private TextView status;
    private TextView firmwareLabel;
    private ArrayAdapter<String> voiceAdapter;

    private int speedMax = 9;
    private int formantMax = 9;
    private int lastVoiceIndex = -1;
    private boolean restoringUi = false;
    // Saved settings are written only after they have been loaded. A failed
    // firmware load must not overwrite them with the default control values.
    private boolean paramsLoaded = false;

    private class ParamSlider {
        final String title;
        final int max;
        final TextView label;
        final SeekBar bar;

        ParamSlider(String title, int max) {
            this.title = title;
            this.max = max;
            label = new TextView(MainActivity.this);
            label.setPadding(0, dp(12), 0, 0);
            bar = new SeekBar(MainActivity.this);
            bar.setMax(max);
            bar.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
                @Override
                public void onProgressChanged(SeekBar seekBar, int progress, boolean fromUser) {
                    refresh();
                    saveParams();
                }

                @Override
                public void onStartTrackingTouch(SeekBar seekBar) {
                }

                @Override
                public void onStopTrackingTouch(SeekBar seekBar) {
                }
            });
            refresh();
        }

        void refresh() {
            label.setText(title + ": " + bar.getProgress() + " (0-" + max + ")");
        }

        void set(int v) {
            bar.setProgress(clamp(v, 0, max));
            refresh();
        }

        int get() {
            return bar.getProgress();
        }
    }

    private static int clamp(int v, int lo, int hi) {
        if (v < lo) return lo;
        if (v > hi) return hi;
        return v;
    }

    static {
        System.loadLibrary("droidrc8650");
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(buildUi());
        setControlsEnabled(false);

        File saved = new File(Rc8650TtsService.storageDir(this), "firmware.srec");
        if (!saved.exists()) {
            // Allow a firmware image to be pushed with adb to
            // /sdcard/Android/data/com.droidrc8650/files/ for testing.
            File ext = getExternalFilesDir(null);
            File[] candidates = ext == null ? null : ext.listFiles();
            if (candidates != null) {
                for (File f : candidates) {
                    if (f.isFile() && f.getName().endsWith(".srec")) {
                        try {
                            byte[] data = readAll(new java.io.FileInputStream(f));
                            FileOutputStream out = new FileOutputStream(saved);
                            try {
                                out.write(data);
                            } finally {
                                out.close();
                            }
                        } catch (Exception ignored) {
                        }
                        break;
                    }
                }
            }
        }
        if (saved.exists()) {
            try {
                byte[] data = readAll(new java.io.FileInputStream(saved));
                openFirmware(data, false);
            } catch (Exception e) {
                setStatus("Could not read saved firmware: " + e.getMessage());
            }
        } else {
            setStatus("Choose an RC8650 firmware (.srec) file to start.");
        }
    }

    @Override
    protected void onDestroy() {
        stopAndWait();
        synchronized (lock) {
            if (engine != 0) {
                nativeClose(engine);
                engine = 0;
            }
        }
        super.onDestroy();
    }

    private int dp(int v) {
        return Math.round(getResources().getDisplayMetrics().density * v);
    }

    private View buildUi() {
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        int p = dp(16);
        root.setPadding(p, p, p, p);

        TextView title = new TextView(this);
        title.setText("Droid rc8650");
        title.setTextSize(24);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        root.addView(title);

        TextView sub = new TextView(this);
        sub.setText("RC8650 / RC8660 speech synthesizer emulator");
        sub.setTextSize(13);
        root.addView(sub);

        firmwareLabel = new TextView(this);
        firmwareLabel.setText("Firmware: none");
        firmwareLabel.setPadding(0, dp(10), 0, 0);
        root.addView(firmwareLabel);

        loadBtn = new Button(this);
        loadBtn.setText("Choose firmware (.srec)");
        loadBtn.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT);
                i.addCategory(Intent.CATEGORY_OPENABLE);
                // No EXTRA_MIME_TYPES: a .srec file often has no MIME type,
                // and some file pickers hide files when a MIME list is given.
                i.setType("*/*");
                try {
                    startActivityForResult(i, REQ_PICK);
                } catch (Exception e) {
                    Toast.makeText(MainActivity.this,
                            "No file picker: " + e.getMessage(), Toast.LENGTH_LONG).show();
                }
            }
        });
        root.addView(loadBtn);

        input = new EditText(this);
        input.setHint("Text to speak");
        input.setInputType(InputType.TYPE_CLASS_TEXT
                | InputType.TYPE_TEXT_FLAG_MULTI_LINE
                | InputType.TYPE_TEXT_FLAG_CAP_SENTENCES);
        input.setMinLines(3);
        input.setMaxLines(6);
        input.setText("Hello from the RC8650 emulator.");
        LinearLayout.LayoutParams ip = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        ip.topMargin = dp(10);
        root.addView(input, ip);

        LinearLayout buttons = new LinearLayout(this);
        buttons.setOrientation(LinearLayout.HORIZONTAL);
        buttons.setPadding(0, dp(8), 0, 0);

        speakBtn = new Button(this);
        speakBtn.setText("Speak");
        speakBtn.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                speak();
            }
        });
        LinearLayout.LayoutParams bp = new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        buttons.addView(speakBtn, bp);

        stopBtn = new Button(this);
        stopBtn.setText("Stop");
        stopBtn.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                stopAndWait();
                setStatus("Stopped.");
            }
        });
        buttons.addView(stopBtn, new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        root.addView(buttons);

        TextView vl = new TextView(this);
        vl.setText("Voice");
        vl.setPadding(0, dp(12), 0, 0);
        root.addView(vl);

        voiceSpinner = new Spinner(this);
        voiceAdapter = new ArrayAdapter<String>(this,
                android.R.layout.simple_spinner_item, new ArrayList<String>());
        voiceAdapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item);
        voiceSpinner.setAdapter(voiceAdapter);
        voiceSpinner.setOnItemSelectedListener(new AdapterView.OnItemSelectedListener() {
            @Override
            public void onItemSelected(AdapterView<?> parent, View view, int pos, long id) {
                if (restoringUi || pos == lastVoiceIndex) return;
                lastVoiceIndex = pos;
                String vid = null;
                synchronized (lock) {
                    if (engine != 0 && formantBar != null)
                        vid = Rc8650TtsService.makeVoiceId(pos, nativeVoiceName(engine, pos));
                }
                if (vid == null) return;
                Rc8650TtsService.writeSavedVoiceId(Rc8650TtsService.storageDir(MainActivity.this), vid);
                snapVoiceParams(pos);
            }

            @Override
            public void onNothingSelected(AdapterView<?> parent) {
            }
        });
        root.addView(voiceSpinner);

        speedLabel = new TextView(this);
        speedLabel.setPadding(0, dp(12), 0, 0);
        root.addView(speedLabel);

        speedBar = new SeekBar(this);
        speedBar.setMax(speedMax);
        speedBar.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override
            public void onProgressChanged(SeekBar seekBar, int progress, boolean fromUser) {
                updateLabels();
            }

            @Override
            public void onStartTrackingTouch(SeekBar seekBar) {
            }

            @Override
            public void onStopTrackingTouch(SeekBar seekBar) {
            }
        });
        root.addView(speedBar);

        formantLabel = new TextView(this);
        formantLabel.setPadding(0, dp(12), 0, 0);
        root.addView(formantLabel);

        formantBar = new SeekBar(this);
        formantBar.setMax(formantMax);
        formantBar.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override
            public void onProgressChanged(SeekBar seekBar, int progress, boolean fromUser) {
                updateLabels();
                saveParams();
            }

            @Override
            public void onStartTrackingTouch(SeekBar seekBar) {
            }

            @Override
            public void onStopTrackingTouch(SeekBar seekBar) {
            }
        });
        root.addView(formantBar);

        pitchRow = new ParamSlider("Pitch (nP)", 99);
        root.addView(pitchRow.label);
        root.addView(pitchRow.bar);

        volumeRow = new ParamSlider("Volume (nV)", 9);
        root.addView(volumeRow.label);
        root.addView(volumeRow.bar);

        articRow = new ParamSlider("Articulation (nA)", 9);
        root.addView(articRow.label);
        root.addView(articRow.bar);

        exprRow = new ParamSlider("Expression (nE)", 9);
        root.addView(exprRow.label);
        root.addView(exprRow.bar);

        reverbRow = new ParamSlider("Reverb (nR)", 9);
        root.addView(reverbRow.label);
        root.addView(reverbRow.bar);

        delayRow = new ParamSlider("Word delay (nT)", 15);
        root.addView(delayRow.label);
        root.addView(delayRow.bar);

        TextView tl = new TextView(this);
        tl.setText("Tone (nX)");
        tl.setPadding(0, dp(12), 0, 0);
        root.addView(tl);
        toneSpinner = new Spinner(this);
        ArrayAdapter<String> toneAdapter = new ArrayAdapter<String>(this,
                android.R.layout.simple_spinner_item, TONE_LABELS);
        toneAdapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item);
        toneSpinner.setAdapter(toneAdapter);
        toneSpinner.setOnItemSelectedListener(new AdapterView.OnItemSelectedListener() {
            @Override
            public void onItemSelected(AdapterView<?> parent, View view, int pos, long id) {
                saveParams();
            }

            @Override
            public void onNothingSelected(AdapterView<?> parent) {
            }
        });
        root.addView(toneSpinner);

        TextView pl = new TextView(this);
        pl.setText("Punctuation (nB)");
        pl.setPadding(0, dp(12), 0, 0);
        root.addView(pl);
        punctuationSpinner = new Spinner(this);
        ArrayAdapter<String> puncAdapter = new ArrayAdapter<String>(this,
                android.R.layout.simple_spinner_item, PUNC_LABELS);
        puncAdapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item);
        punctuationSpinner.setAdapter(puncAdapter);
        punctuationSpinner.setSelection(1, false); // default: Some symbols
        punctuationSpinner.setOnItemSelectedListener(new AdapterView.OnItemSelectedListener() {
            @Override
            public void onItemSelected(AdapterView<?> parent, View view, int pos, long id) {
                saveParams();
            }

            @Override
            public void onNothingSelected(AdapterView<?> parent) {
            }
        });
        root.addView(punctuationSpinner);

        CompoundButton.OnCheckedChangeListener checkListener = new CompoundButton.OnCheckedChangeListener() {
            @Override
            public void onCheckedChanged(CompoundButton buttonView, boolean isChecked) {
                saveParams();
            }
        };
        numbersBox = new CheckBox(this);
        numbersBox.setText("Read numbers as numbers");
        numbersBox.setChecked(true);
        numbersBox.setOnCheckedChangeListener(checkListener);
        root.addView(numbersBox);

        leadingZerosBox = new CheckBox(this);
        leadingZerosBox.setText("Speak leading zeros");
        leadingZerosBox.setChecked(true);
        leadingZerosBox.setOnCheckedChangeListener(checkListener);
        root.addView(leadingZerosBox);

        yearsBox = new CheckBox(this);
        yearsBox.setText("Read four-digit numbers as years");
        yearsBox.setChecked(true);
        yearsBox.setOnCheckedChangeListener(checkListener);
        root.addView(yearsBox);

        TextView fl = new TextView(this);
        fl.setText("Output filter");
        fl.setPadding(0, dp(12), 0, 0);
        root.addView(fl);

        filterSpinner = new Spinner(this);
        ArrayAdapter<String> filterAdapter = new ArrayAdapter<String>(this,
                android.R.layout.simple_spinner_item, FILTER_LABELS);
        filterAdapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item);
        filterSpinner.setAdapter(filterAdapter);
        int savedFilter = Rc8650TtsService.readSavedFilterHz(Rc8650TtsService.storageDir(this));
        int filterPos = 0;
        for (int i = 0; i < FILTER_HZ.length; i++)
            if (FILTER_HZ[i] == savedFilter) { filterPos = i; break; }
        filterSpinner.setSelection(filterPos);
        filterSpinner.setOnItemSelectedListener(new AdapterView.OnItemSelectedListener() {
            @Override
            public void onItemSelected(AdapterView<?> parent, View view, int pos, long id) {
                Rc8650TtsService.writeSavedText(Rc8650TtsService.storageDir(MainActivity.this),
                        Rc8650TtsService.FILTER_FILE, String.valueOf(FILTER_HZ[pos]));
            }

            @Override
            public void onNothingSelected(AdapterView<?> parent) {
            }
        });
        root.addView(filterSpinner);

        TextView rl = new TextView(this);
        rl.setText("Resampling");
        rl.setPadding(0, dp(12), 0, 0);
        root.addView(rl);

        resamplingSpinner = new Spinner(this);
        ArrayAdapter<String> resAdapter = new ArrayAdapter<String>(this,
                android.R.layout.simple_spinner_item, RESAMPLING_LABELS);
        resAdapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item);
        resamplingSpinner.setAdapter(resAdapter);
        String savedResampling = Rc8650TtsService.readSavedResampling(Rc8650TtsService.storageDir(this));
        int resPos = 0;
        for (int i = 0; i < RESAMPLING_KEYS.length; i++)
            if (RESAMPLING_KEYS[i].equals(savedResampling)) { resPos = i; break; }
        resamplingSpinner.setSelection(resPos);
        resamplingSpinner.setOnItemSelectedListener(new AdapterView.OnItemSelectedListener() {
            @Override
            public void onItemSelected(AdapterView<?> parent, View view, int pos, long id) {
                Rc8650TtsService.writeSavedText(Rc8650TtsService.storageDir(MainActivity.this),
                        Rc8650TtsService.RESAMPLING_FILE, RESAMPLING_KEYS[pos]);
            }

            @Override
            public void onNothingSelected(AdapterView<?> parent) {
            }
        });
        root.addView(resamplingSpinner);

        status = new TextView(this);
        status.setPadding(0, dp(16), 0, 0);
        status.setText("Loading...");
        root.addView(status);

        TextView footer = new TextView(this);
        footer.setText("Emulator core: librc8650 (GPL-3.0). Firmware is not included.");
        footer.setTextSize(11);
        footer.setPadding(0, dp(16), 0, 0);
        root.addView(footer);

        ScrollView scroll = new ScrollView(this);
        scroll.addView(root);
        updateLabels();
        return scroll;
    }

    private void updateLabels() {
        speedLabel.setText("Speed: " + speedBar.getProgress() + " (0-" + speedMax + ")");
        formantLabel.setText("Formant: " + formantBar.getProgress()
                + " (0-" + formantMax + ")");
    }

    private void setControlsEnabled(boolean on) {
        speakBtn.setEnabled(on);
        stopBtn.setEnabled(on);
        input.setEnabled(on);
        voiceSpinner.setEnabled(on);
        speedBar.setEnabled(on);
        formantBar.setEnabled(on);
        pitchRow.bar.setEnabled(on);
        volumeRow.bar.setEnabled(on);
        articRow.bar.setEnabled(on);
        exprRow.bar.setEnabled(on);
        reverbRow.bar.setEnabled(on);
        delayRow.bar.setEnabled(on);
        toneSpinner.setEnabled(on);
        punctuationSpinner.setEnabled(on);
        numbersBox.setEnabled(on);
        leadingZerosBox.setEnabled(on);
        yearsBox.setEnabled(on);
    }

    /** Spinner position -> chip nB punctuation mode (1, 2 or 3). */
    private static int puncToChipMode(int pos) {
        return pos <= 0 ? 1 : (pos == 1 ? 2 : 3);
    }

    /** Chip nB punctuation mode -> spinner position. */
    private static int chipModeToPuncPos(int mode) {
        return mode <= 1 ? 0 : (mode == 2 ? 1 : 2);
    }

    private int[] collectParams() {
        int punct = puncToChipMode(Math.max(0, punctuationSpinner.getSelectedItemPosition()));
        int pfr = punct
                | (numbersBox.isChecked() ? 4 : 0)
                | (leadingZerosBox.isChecked() ? 8 : 0)
                | (yearsBox.isChecked() ? 0 : 16);
        return new int[]{
                pitchRow.get(), articRow.get(), formantBar.getProgress(),
                Math.max(0, toneSpinner.getSelectedItemPosition()),
                exprRow.get(), reverbRow.get(), delayRow.get(),
                volumeRow.get(), pfr};
    }

    /** Save every chip parameter for the TTS service (and the next app start). */
    private void saveParams() {
        if (restoringUi || !paramsLoaded) return;
        StringBuilder sb = new StringBuilder();
        sb.append("pitch=").append(pitchRow.get()).append('\n');
        sb.append("articulation=").append(articRow.get()).append('\n');
        sb.append("formant=").append(formantBar.getProgress()).append('\n');
        sb.append("tone=").append(Math.max(0, toneSpinner.getSelectedItemPosition())).append('\n');
        sb.append("expression=").append(exprRow.get()).append('\n');
        sb.append("reverb=").append(reverbRow.get()).append('\n');
        sb.append("worddelay=").append(delayRow.get()).append('\n');
        sb.append("volume=").append(volumeRow.get()).append('\n');
        sb.append("punctuation=").append(puncToChipMode(Math.max(0,
                punctuationSpinner.getSelectedItemPosition()))).append('\n');
        sb.append("numbers=").append(numbersBox.isChecked() ? 1 : 0).append('\n');
        sb.append("leadingzeros=").append(leadingZerosBox.isChecked() ? 1 : 0).append('\n');
        sb.append("years=").append(yearsBox.isChecked() ? 1 : 0);
        Rc8650TtsService.writeSavedText(Rc8650TtsService.storageDir(this), Rc8650TtsService.PARAMS_FILE, sb.toString());
    }

    /** After a voice change: snap the voice-linked controls to its preset. */
    private void snapVoiceParams(int pos) {
        restoringUi = true;
        try {
            synchronized (lock) {
                if (engine == 0) return;
                pitchRow.set(nativeVoiceParam(engine, pos, 0));
                articRow.set(nativeVoiceParam(engine, pos, 1));
                formantBar.setProgress(clamp(nativeVoiceParam(engine, pos, 2), 0, formantMax));
                toneSpinner.setSelection(clamp(nativeVoiceParam(engine, pos, 3), 0, 2));
                exprRow.set(nativeVoiceParam(engine, pos, 4));
                reverbRow.set(nativeVoiceParam(engine, pos, 5));
                delayRow.set(nativeVoiceParam(engine, pos, 6));
                updateLabels();
            }
        } finally {
            restoringUi = false;
        }
        saveParams();
    }

    /** Restore the saved parameters, with the voice preset as fallback. */
    private void loadParamsFromSavedOrPreset(int pos) {
        restoringUi = true;
        try {
            int[] saved = Rc8650TtsService.readSavedParams(Rc8650TtsService.storageDir(this));
            int[] preset = new int[9];
            synchronized (lock) {
                if (engine != 0) {
                    preset[0] = nativeVoiceParam(engine, pos, 0);
                    preset[1] = nativeVoiceParam(engine, pos, 1);
                    preset[2] = nativeVoiceParam(engine, pos, 2);
                    preset[3] = nativeVoiceParam(engine, pos, 3);
                    preset[4] = nativeVoiceParam(engine, pos, 4);
                    preset[5] = nativeVoiceParam(engine, pos, 5);
                    preset[6] = nativeVoiceParam(engine, pos, 6);
                }
            }
            preset[7] = 5;
            preset[8] = 14; // Some punctuation, numbers, leading zeros, years
            int pfr = saved[8] >= 0 ? saved[8] : preset[8];
            pitchRow.set(saved[0] >= 0 ? saved[0] : preset[0]);
            articRow.set(saved[1] >= 0 ? saved[1] : preset[1]);
            formantBar.setProgress(clamp(saved[2] >= 0 ? saved[2] : preset[2], 0, formantMax));
            toneSpinner.setSelection(clamp(saved[3] >= 0 ? saved[3] : preset[3], 0, 2));
            exprRow.set(saved[4] >= 0 ? saved[4] : preset[4]);
            reverbRow.set(saved[5] >= 0 ? saved[5] : preset[5]);
            delayRow.set(saved[6] >= 0 ? saved[6] : preset[6]);
            volumeRow.set(saved[7] >= 0 ? saved[7] : preset[7]);
            punctuationSpinner.setSelection(chipModeToPuncPos(pfr & 3));
            numbersBox.setChecked((pfr & 4) != 0);
            leadingZerosBox.setChecked((pfr & 8) != 0);
            yearsBox.setChecked((pfr & 16) == 0);
            updateLabels();
        } finally {
            restoringUi = false;
            paramsLoaded = true;
        }
    }

    private void setStatus(final String msg) {
        runOnUiThread(new Runnable() {
            @Override
            public void run() {
                status.setText(msg);
            }
        });
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode != REQ_PICK || resultCode != RESULT_OK || data == null)
            return;
        Uri uri = data.getData();
        if (uri == null) return;
        try {
            InputStream in = getContentResolver().openInputStream(uri);
            if (in == null) {
                Toast.makeText(this, "Cannot open file", Toast.LENGTH_LONG).show();
                return;
            }
            byte[] bytes = decodeFirmware(readAll(in));
            openFirmware(bytes, true);
            boolean opened;
            synchronized (lock) {
                opened = engine != 0;
            }
            File saved = new File(Rc8650TtsService.storageDir(this), "firmware.srec");
            if (!opened) {
                // A bad pick closed the engine. Reload the saved image so the
                // app keeps working with the firmware it had.
                if (saved.exists()) {
                    try {
                        byte[] old = readAll(new java.io.FileInputStream(saved));
                        openFirmware(old, false);
                        Toast.makeText(this,
                                "Could not load the new file. Kept the old firmware.",
                                Toast.LENGTH_LONG).show();
                    } catch (Exception ignored) {
                    }
                }
            } else {
                // Save the unpacked S-record text for the TTS service and the
                // next start. Do not overwrite a good image with a bad pick.
                File tmp = new File(saved.getParentFile(), "firmware.srec.tmp");
                FileOutputStream out = new FileOutputStream(tmp);
                try {
                    out.write(bytes);
                } finally {
                    out.close();
                }
                if (!tmp.renameTo(saved)) {
                    FileOutputStream out2 = new FileOutputStream(saved);
                    try {
                        out2.write(bytes);
                    } finally {
                        out2.close();
                    }
                    tmp.delete();
                }
            }
        } catch (Exception e) {
            Toast.makeText(this, "Load failed: " + e.getMessage(), Toast.LENGTH_LONG).show();
        }
    }

    /** Accept a raw .srec, a gzip-compressed .srec.gz, or a file with a UTF-8 BOM. */
    private static byte[] decodeFirmware(byte[] raw) throws Exception {
        if (raw.length >= 2 && (raw[0] & 0xff) == 0x1f && (raw[1] & 0xff) == 0x8b) {
            return readAll(new GZIPInputStream(new ByteArrayInputStream(raw)));
        }
        if (raw.length >= 3 && (raw[0] & 0xff) == 0xef
                && (raw[1] & 0xff) == 0xbb && (raw[2] & 0xff) == 0xbf) {
            byte[] out = new byte[raw.length - 3];
            System.arraycopy(raw, 3, out, 0, out.length);
            return out;
        }
        return raw;
    }

    private static byte[] readAll(InputStream in) throws Exception {
        try {
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            byte[] buf = new byte[16384];
            int n;
            while ((n = in.read(buf)) != -1) {
                if (n > 0) bos.write(buf, 0, n);
                if (bos.size() > 8 * 1024 * 1024)
                    throw new Exception("file is too large for a firmware image");
            }
            return bos.toByteArray();
        } finally {
            in.close();
        }
    }

    private void openFirmware(byte[] srec, boolean announce) {
        stopAndWait();
        long h;
        synchronized (lock) {
            if (engine != 0) {
                nativeClose(engine);
                engine = 0;
            }
            try {
                h = nativeOpen(srec);
            } catch (RuntimeException e) {
                setControlsEnabled(false);
                firmwareLabel.setText("Firmware: not loaded");
                setStatus("Firmware error: " + e.getMessage());
                if (announce)
                    Toast.makeText(this, "Firmware error: " + e.getMessage(),
                            Toast.LENGTH_LONG).show();
                return;
            }
            engine = h;
            speedMax = Math.max(0, nativeSpeedMax(h));
            formantMax = Math.max(0, nativeFormantMax(h));
            int nv = nativeVoiceCount(h);
            int selected = 0;
            restoringUi = true;
            try {
                voiceAdapter.clear();
                for (int i = 0; i < nv; i++)
                    voiceAdapter.add((i + 1) + ". " + nativeVoiceName(h, i));
                voiceAdapter.notifyDataSetChanged();
                String savedId = Rc8650TtsService.readSavedVoiceId(Rc8650TtsService.storageDir(this));
                if (savedId != null) {
                    for (int i = 0; i < nv; i++) {
                        if (savedId.equals(Rc8650TtsService.makeVoiceId(i, nativeVoiceName(h, i)))) {
                            selected = i;
                            break;
                        }
                    }
                }
                lastVoiceIndex = selected;
                voiceSpinner.setSelection(selected);
            } finally {
                restoringUi = false;
            }
            int selectedVoice = selected;
            speedBar.setMax(speedMax);
            speedBar.setProgress(Math.min(speedMax, nativeDefaultSpeed(h)));
            formantBar.setMax(formantMax);
            loadParamsFromSavedOrPreset(selectedVoice);
            updateLabels();
            firmwareLabel.setText("Firmware: " + nativeInfo(h));
        }
        setControlsEnabled(true);
        String info;
        synchronized (lock) {
            info = nativeInfo(engine);
        }
        setStatus("Ready - " + info);
        if (announce)
            Toast.makeText(this, "Firmware loaded", Toast.LENGTH_SHORT).show();
    }

    private void speak() {
        String text = input.getText().toString().trim();
        if (text.isEmpty()) {
            Toast.makeText(this, "Type some text first", Toast.LENGTH_SHORT).show();
            return;
        }
        if (engine == 0) {
            setStatus("Load a firmware image first.");
            return;
        }
        stopAndWait();
        final long h;
        synchronized (lock) {
            h = engine;
        }
        if (h == 0) return;
        final String say = text;
        final int voice = Math.max(0, voiceSpinner.getSelectedItemPosition());
        final int speed = speedBar.getProgress();
        final int formant = formantBar.getProgress();
        final int filter = FILTER_HZ[Math.max(0, filterSpinner.getSelectedItemPosition())];
        final int resampling = Math.max(0, resamplingSpinner.getSelectedItemPosition());
        final int outRate = resampling == 0 ? SMOOTH_OUT_RATE : STAGE_OUT_RATE;
        final int[] params = collectParams();
        stopRequested = false;
        setStatus("Speaking...");
        speakThread = new Thread(new Runnable() {
            @Override
            public void run() {
                runSpeak(h, say, voice, speed, formant, filter, resampling, outRate, params);
            }
        }, "rc8650-speak");
        speakThread.start();
    }

    private void stopAndWait() {
        Thread t = speakThread;
        if (t == null) return;
        stopRequested = true;
        try {
            t.join(3000);
        } catch (InterruptedException ignored) {
            Thread.currentThread().interrupt();
        }
        speakThread = null;
    }

    private void runSpeak(long h, String text, int voice, int speed, int formant,
                          int filter, int resampling, int outRate, int[] params) {
        AudioTrack track = null;
        try {
            List<String> pieces = Rc8650TtsService.splitText(
                Rc8650TtsService.sanitizeAscii(text), 1200);
        if (pieces.isEmpty()) {
            setStatus("Ready.");
            return;
        }
        synchronized (lock) {
                nativeSetStage(h, resampling, filter);
                nativeSetParams(h, params);
            }
            int minBuf = AudioTrack.getMinBufferSize(outRate,
                    AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT);
            int bufBytes = Math.max(minBuf, CHUNK * 2 * 4);
            track = new AudioTrack.Builder()
                    .setAudioAttributes(new AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_MEDIA)
                            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                            .build())
                    .setAudioFormat(new AudioFormat.Builder()
                            .setSampleRate(outRate)
                            .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                            .build())
                    .setBufferSizeInBytes(bufBytes)
                    .setTransferMode(AudioTrack.MODE_STREAM)
                    .build();
            track.play();
            short[] buf = new short[CHUNK];
            // One piece at a time: the chip's input buffer is 2 KB.
            for (int piece = 0; piece < pieces.size() && !stopRequested; piece++) {
                synchronized (lock) {
                    if (engine != h) break;
                    nativeSay(h, pieces.get(piece), voice, speed, formant);
                }
                while (!stopRequested) {
                    int n;
                    synchronized (lock) {
                        if (engine != h) break;
                        n = nativeRead(h, buf);
                    }
                    if (n <= 0) break;
                    int off = 0;
                    while (off < n && !stopRequested) {
                        int w = track.write(buf, off, n - off);
                        if (w <= 0) break;
                        off += w;
                    }
                }
            }
            boolean wasStopped = stopRequested;
            if (wasStopped) {
                synchronized (lock) {
                    if (engine == h) nativeStop(h);
                }
            }
            try {
                track.stop();
            } catch (Exception ignored) {
            }
            if (!wasStopped)
                setStatus("Ready - finished.");
        } catch (Throwable e) {
            setStatus("Audio error: " + e);
        } finally {
            if (track != null) {
                try {
                    track.release();
                } catch (Exception ignored) {
                }
            }
        }
    }
}
