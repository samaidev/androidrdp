package com.literdp.client;

import android.app.Activity;
import android.os.Bundle;
import android.view.View;
import android.widget.ArrayAdapter;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.Spinner;

/** 连接配置编辑页。 */
public class ConnectionEditor extends Activity {
    private Store store;
    private Store.Connection con;

    private EditText etName, etHost, etPort, etUser, etPass, etDomain, etWidth, etHeight;
    private Spinner spResolution, spColor, spSecurity;
    private CheckBox cbWallpaper, cbWinDrag, cbMenuAnim, cbThemes, cbFontSmooth;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_editor);
        store = new Store(this);
        con = new Store.Connection();
        long id = getIntent().getLongExtra("id", -1);
        if (id >= 0) {
            for (Store.Connection c : store.list()) {
                if (c.id == id) {
                    con = c;
                    break;
                }
            }
        }
        bindViews();
        fillForm();
    }

    private void bindViews() {
        etName = (EditText) findViewById(R.id.etName);
        etHost = (EditText) findViewById(R.id.etHost);
        etPort = (EditText) findViewById(R.id.etPort);
        etUser = (EditText) findViewById(R.id.etUser);
        etPass = (EditText) findViewById(R.id.etPass);
        etDomain = (EditText) findViewById(R.id.etDomain);
        spResolution = (Spinner) findViewById(R.id.spResolution);
        spColor = (Spinner) findViewById(R.id.spColor);
        spSecurity = (Spinner) findViewById(R.id.spSecurity);
        cbWallpaper = (CheckBox) findViewById(R.id.cbWallpaper);
        cbWinDrag = (CheckBox) findViewById(R.id.cbWinDrag);
        cbMenuAnim = (CheckBox) findViewById(R.id.cbMenuAnim);
        cbThemes = (CheckBox) findViewById(R.id.cbThemes);
        cbFontSmooth = (CheckBox) findViewById(R.id.cbFontSmooth);

        ArrayAdapter<CharSequence> res = ArrayAdapter.createFromResource(this,
                R.array.resolutions, android.R.layout.simple_spinner_item);
        res.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item);
        spResolution.setAdapter(res);
        ArrayAdapter<CharSequence> col = ArrayAdapter.createFromResource(this,
                R.array.color_depths, android.R.layout.simple_spinner_item);
        col.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item);
        spColor.setAdapter(col);
        ArrayAdapter<CharSequence> sec = ArrayAdapter.createFromResource(this,
                R.array.security_modes, android.R.layout.simple_spinner_item);
        sec.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item);
        spSecurity.setAdapter(sec);

        findViewById(R.id.btnSave).setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) { saveAndFinish(); }
        });
        findViewById(R.id.btnCancel).setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) { finish(); }
        });
    }

    private void fillForm() {
        etName.setText(con.name);
        etHost.setText(con.host);
        etPort.setText(String.valueOf(con.port));
        etUser.setText(con.username);
        etPass.setText(con.password);
        etDomain.setText(con.domain);
        String[] resValues = getResources().getStringArray(R.array.resolution_values);
        String target = con.width + "x" + con.height;
        int sel = 0;
        for (int i = 0; i < resValues.length; i++) {
            if (resValues[i].equals(target)) {
                sel = i;
                break;
            }
        }
        spResolution.setSelection(sel);
        String[] colValues = getResources().getStringArray(R.array.color_values);
        String ct = String.valueOf(con.colorDepth);
        int cs = 0;
        for (int i = 0; i < colValues.length; i++) {
            if (colValues[i].equals(ct)) {
                cs = i;
                break;
            }
        }
        spColor.setSelection(cs);
        spSecurity.setSelection(Math.max(0, Math.min(3, con.securityMode)));
        cbWallpaper.setChecked(con.disableWallpaper);
        cbWinDrag.setChecked(con.disableFullWindowDrag);
        cbMenuAnim.setChecked(con.disableMenuAnimations);
        cbThemes.setChecked(con.disableTheming);
        cbFontSmooth.setChecked(con.enableFontSmoothing);
    }

    private void saveAndFinish() {
        con.name = etName.getText().toString().trim();
        con.host = etHost.getText().toString().trim();
        try {
            con.port = Integer.parseInt(etPort.getText().toString().trim());
        } catch (Exception e) {
            con.port = 3389;
        }
        if (con.port <= 0 || con.port > 65535) con.port = 3389;
        con.username = etUser.getText().toString().trim();
        con.password = etPass.getText().toString();
        con.domain = etDomain.getText().toString().trim();
        String res = getResources().getStringArray(R.array.resolution_values)[spResolution.getSelectedItemPosition()];
        int ix = res.indexOf('x');
        if (ix > 0) {
            try {
                con.width = Integer.parseInt(res.substring(0, ix));
                con.height = Integer.parseInt(res.substring(ix + 1));
            } catch (Exception ignored) {
            }
        }
        if (con.width <= 0 || con.width > 4096) con.width = 1280;
        if (con.height <= 0 || con.height > 4096) con.height = 720;
        String cd = getResources().getStringArray(R.array.color_values)[spColor.getSelectedItemPosition()];
        try {
            con.colorDepth = Integer.parseInt(cd);
        } catch (Exception e) {
            con.colorDepth = 32;
        }
        con.securityMode = spSecurity.getSelectedItemPosition();
        con.disableWallpaper = cbWallpaper.isChecked();
        con.disableFullWindowDrag = cbWinDrag.isChecked();
        con.disableMenuAnimations = cbMenuAnim.isChecked();
        con.disableTheming = cbThemes.isChecked();
        con.enableFontSmoothing = cbFontSmooth.isChecked();
        if (con.name.isEmpty()) con.name = con.host;
        store.save(con);
        setResult(RESULT_OK);
        finish();
    }
}
