package com.literdp.client;

import android.app.Activity;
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
    }
}
