package com.literdp.client;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.DialogInterface;
import android.os.Bundle;
import android.view.View;
import android.widget.AdapterView;
import android.widget.ArrayAdapter;
import android.widget.CheckBox;
import android.widget.CompoundButton;
import android.widget.Spinner;

/** 应用设置页 (缩放/触控模式/证书策略/屏幕常亮)。 */
public class SettingsActivity extends Activity {
    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_settings);
        Spinner spScale = (Spinner) findViewById(R.id.spScale);
        Spinner spTouch = (Spinner) findViewById(R.id.spTouch);
        final CheckBox cbTrust = (CheckBox) findViewById(R.id.cbTrust);
        final CheckBox cbKeepOn = (CheckBox) findViewById(R.id.cbKeepOn);

        ArrayAdapter<CharSequence> sa = ArrayAdapter.createFromResource(this,
                R.array.scale_modes, android.R.layout.simple_spinner_item);
        sa.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item);
        spScale.setAdapter(sa);
        ArrayAdapter<CharSequence> ta = ArrayAdapter.createFromResource(this,
                R.array.touch_modes, android.R.layout.simple_spinner_item);
        ta.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item);
        spTouch.setAdapter(ta);

        spScale.setSelection(Prefs.getScaleMode(this));
        spTouch.setSelection(Prefs.getTouchMode(this));
        cbTrust.setChecked(Prefs.getTrustAll(this));
        cbKeepOn.setChecked(Prefs.getKeepScreenOn(this));

        spScale.setOnItemSelectedListener(new AdapterView.OnItemSelectedListener() {
            public void onItemSelected(AdapterView<?> p, View v, int pos, long id) {
                Prefs.setScaleMode(SettingsActivity.this, pos);
            }

            public void onNothingSelected(AdapterView<?> p) {
            }
        });
        spTouch.setOnItemSelectedListener(new AdapterView.OnItemSelectedListener() {
            public void onItemSelected(AdapterView<?> p, View v, int pos, long id) {
                Prefs.setTouchMode(SettingsActivity.this, pos);
            }

            public void onNothingSelected(AdapterView<?> p) {
            }
        });
        cbTrust.setOnCheckedChangeListener(new CompoundButton.OnCheckedChangeListener() {
            public void onCheckedChanged(CompoundButton b, boolean checked) {
                Prefs.setTrustAll(SettingsActivity.this, checked);
            }
        });
        cbKeepOn.setOnCheckedChangeListener(new CompoundButton.OnCheckedChangeListener() {
            public void onCheckedChanged(CompoundButton b, boolean checked) {
                Prefs.setKeepScreenOn(SettingsActivity.this, checked);
            }
        });

        findViewById(R.id.btnSettingsBack).setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) {
                finish();
            }
        });
        findViewById(R.id.btnDebugLog).setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) {
                showDebugLog();
            }
        });
    }

    private void showDebugLog() {
        String crash = DebugLog.readCrashFile(this);
        String fileLog = DebugLog.dumpFile();
        String content = DebugLog.dump();
        if (crash != null) {
            content = "===== 崩溃日志 =====\n" + crash + "\n\n===== 运行日志 =====\n" + content;
        } else if (fileLog != null) {
            content = "===== 文件日志(含上次运行) =====\n" + fileLog + "\n\n===== 本次内存日志 =====\n" + content;
        }
        if (content.trim().isEmpty()) {
            content = getString(R.string.no_log);
        }
        android.widget.TextView tv = new android.widget.TextView(this);
        tv.setText(content);
        tv.setTextSize(11);
        tv.setPadding(20, 20, 20, 20);
        android.widget.ScrollView sv = new android.widget.ScrollView(this);
        sv.addView(tv);
        new AlertDialog.Builder(this)
                .setTitle(R.string.view_debug_log)
                .setView(sv)
                .setPositiveButton(R.string.copy_log, new DialogInterface.OnClickListener() {
                    public void onClick(DialogInterface d, int w) {
                        try {
                            android.content.ClipboardManager cm = (android.content.ClipboardManager)
                                    getSystemService(android.content.Context.CLIPBOARD_SERVICE);
                            cm.setPrimaryClip(android.content.ClipData.newPlainText(
                                    "literdp-log", DebugLog.dump()));
                            ToastHelper.show(SettingsActivity.this, R.string.log_copied);
                        } catch (Throwable t) {
                            DebugLog.e("复制日志失败", t);
                        }
                    }
                })
                .setNeutralButton(R.string.clear_log, new DialogInterface.OnClickListener() {
                    public void onClick(DialogInterface d, int w) {
                        DebugLog.clear();
                        try {
                            new java.io.File(getFilesDir(), "literdp-crash.log").delete();
                        } catch (Throwable ignored) {
                        }
                    }
                })
                .setNegativeButton(android.R.string.cancel, null)
                .show();
    }
}
