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
        final CheckBox cbDebug = (CheckBox) findViewById(R.id.cbDebugServer);
        final android.widget.EditText etDebugPort = (android.widget.EditText) findViewById(R.id.etDebugPort);
        final android.widget.TextView tvDebugAddr = (android.widget.TextView) findViewById(R.id.tvDebugAddr);
        final android.widget.EditText etUpdateUrl = (android.widget.EditText) findViewById(R.id.etUpdateUrl);
        final CheckBox cbAutoUpdate = (CheckBox) findViewById(R.id.cbAutoUpdate);
        final android.widget.TextView tvUpdateStatus = (android.widget.TextView) findViewById(R.id.tvUpdateStatus);
        final CheckBox cbUsbRedirect = (CheckBox) findViewById(R.id.cbUsbRedirect);
        final android.widget.TextView tvUsbStatus = (android.widget.TextView) findViewById(R.id.tvUsbStatus);
        if (cbUsbRedirect != null) {
            cbUsbRedirect.setChecked(Prefs.getUsbRedirect(this));
            cbUsbRedirect.setOnCheckedChangeListener(new CompoundButton.OnCheckedChangeListener() {
                public void onCheckedChanged(CompoundButton b, boolean checked) {
                    Prefs.setUsbRedirect(SettingsActivity.this, checked);
                    refreshUsbStatus(tvUsbStatus);
                }
            });
        }
        refreshUsbStatus(tvUsbStatus);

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
        cbDebug.setChecked(Prefs.getDebugServerOn(this));
        etDebugPort.setText(String.valueOf(Prefs.getDebugServerPort(this)));
        refreshDebugAddr(tvDebugAddr);
        etUpdateUrl.setText(Prefs.getUpdateUrl(this));
        cbAutoUpdate.setChecked(Prefs.getAutoUpdate(this));
        refreshUpdateStatus(tvUpdateStatus);

        cbAutoUpdate.setOnCheckedChangeListener(new CompoundButton.OnCheckedChangeListener() {
            public void onCheckedChanged(CompoundButton b, boolean checked) {
                Prefs.setAutoUpdate(SettingsActivity.this, checked);
            }
        });
        etUpdateUrl.setOnFocusChangeListener(new View.OnFocusChangeListener() {
            public void onFocusChange(View v, boolean hasFocus) {
                if (!hasFocus) Prefs.setUpdateUrl(SettingsActivity.this, etUpdateUrl.getText().toString());
            }
        });
        findViewById(R.id.btnCheckUpdate).setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) {
                Prefs.setUpdateUrl(SettingsActivity.this, etUpdateUrl.getText().toString());
                tvUpdateStatus.setText("正在检查更新…");
                Updater.manualCheck(SettingsActivity.this, new Runnable() {
                    public void run() {
                        refreshUpdateStatus(tvUpdateStatus);
                    }
                });
            }
        });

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

        cbDebug.setOnCheckedChangeListener(new CompoundButton.OnCheckedChangeListener() {
            public void onCheckedChanged(CompoundButton b, boolean checked) {
                Prefs.setDebugServerOn(SettingsActivity.this, checked);
                applyDebugSettings(etDebugPort, tvDebugAddr);
            }
        });
        etDebugPort.setOnFocusChangeListener(new View.OnFocusChangeListener() {
            public void onFocusChange(View v, boolean hasFocus) {
                if (!hasFocus) applyDebugSettings(etDebugPort, tvDebugAddr);
            }
        });

        findViewById(R.id.btnSettingsBack).setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) {
                applyDebugSettings(etDebugPort, tvDebugAddr);
                finish();
            }
        });
        findViewById(R.id.btnDebugLog).setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) {
                showDebugLog();
            }
        });
    }

    /** 保存调试端口并按开关重启调试服务。 */
    private void applyDebugSettings(android.widget.EditText etPort, android.widget.TextView tvAddr) {
        int port = DebugServer.DEFAULT_PORT;
        try {
            int v = Integer.parseInt(etPort.getText().toString().trim());
            if (v >= 1024 && v <= 65535) port = v;
        } catch (Throwable ignored) {
        }
        Prefs.setDebugServerPort(this, port);
        etPort.setText(String.valueOf(port));
        DebugServer.apply(this);
        refreshDebugAddr(tvAddr);
    }

    private void refreshUsbStatus(android.widget.TextView tv) {
        if (tv == null) return;
        if (!Prefs.getUsbRedirect(this)) {
            tv.setText(R.string.usb_off);
            return;
        }
        java.util.List<UsbStorage.Drive> usb = UsbStorage.find(
                android.os.Environment.getExternalStorageDirectory() == null ? null
                        : android.os.Environment.getExternalStorageDirectory().getAbsolutePath());
        if (usb.isEmpty()) {
            tv.setText(R.string.usb_none);
        } else {
            StringBuilder sb = new StringBuilder();
            for (UsbStorage.Drive d : usb) {
                if (sb.length() > 0) sb.append("\n");
                sb.append(getString(R.string.usb_found, d.name + ": " + d.path));
            }
            tv.setText(sb.toString());
        }
    }

    private void refreshUpdateStatus(android.widget.TextView tv) {
        if (tv == null) return;
        try {
            tv.setText(getString(R.string.update_status_idle,
                    Updater.currentVersionName(this), Updater.currentVersionCode(this)) + " · " + Updater.getLastStatus());
        } catch (Throwable ignored) {
        }
    }

    private void refreshDebugAddr(android.widget.TextView tvAddr) {
        if (!Prefs.getDebugServerOn(this)) {
            tvAddr.setText(R.string.debug_addr_off);
        } else if (DebugServer.isRunning()) {
            tvAddr.setText(getString(R.string.debug_addr_on, DebugServer.listenAddresses()));
        } else {
            tvAddr.setText(R.string.debug_addr_failed);
        }
    }

    @Override
    protected void onPause() {
        super.onPause();
        try {
            android.widget.EditText etPort = (android.widget.EditText) findViewById(R.id.etDebugPort);
            android.widget.TextView tvAddr = (android.widget.TextView) findViewById(R.id.tvDebugAddr);
            if (etPort != null && tvAddr != null) applyDebugSettings(etPort, tvAddr);
            android.widget.EditText etUpdateUrl = (android.widget.EditText) findViewById(R.id.etUpdateUrl);
            if (etUpdateUrl != null) Prefs.setUpdateUrl(this, etUpdateUrl.getText().toString());
        } catch (Throwable ignored) {
        }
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
