package com.literdp.client;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.DialogInterface;
import android.content.Intent;
import android.os.Bundle;
import android.view.View;
import android.view.ViewGroup;
import android.widget.BaseAdapter;
import android.widget.ListView;
import android.widget.TextView;

import java.util.List;

/**
 * 主界面: 连接列表 (手机/电视通用, 支持焦点导航)。
 */
public class MainActivity extends Activity {
    private Store store;
    private java.util.List<Store.Connection> connections = new java.util.ArrayList<Store.Connection>();
    private ConnectionAdapter adapter;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        try {
            setupUi();
        } catch (Throwable t) {
            DebugUi.showFatal(this, "主界面初始化失败", t);
        }
    }

    private void setupUi() {
        setContentView(R.layout.activity_main);
        store = new Store(this);
        adapter = new ConnectionAdapter();

        ListView list = (ListView) findViewById(R.id.list);
        list.setAdapter(adapter);
        TextView empty = (TextView) findViewById(android.R.id.empty);
        list.setEmptyView(empty);
        list.setOnItemClickListener(new android.widget.AdapterView.OnItemClickListener() {
            public void onItemClick(android.widget.AdapterView<?> parent, View view, int position, long id) {
                try {
                    connectTo(connections.get(position));
                } catch (Throwable t) {
                    DebugUi.showFatal(MainActivity.this, "点击连接时出错", t);
                }
            }
        });
        list.setOnItemLongClickListener(new android.widget.AdapterView.OnItemLongClickListener() {
            public boolean onItemLongClick(android.widget.AdapterView<?> parent, View view, int position, long id) {
                try {
                    DebugLog.d("长按连接项 position=" + position);
                    showActions(position);
                } catch (Throwable t) {
                    DebugLog.e("长按菜单失败", t);
                    ToastHelper.show(MainActivity.this, "长按菜单出错: " + t);
                }
                return true;
            }
        });

        findViewById(R.id.btnAdd).setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) {
                Intent it = new Intent(MainActivity.this, ConnectionEditor.class);
                startActivityForResult(it, 100);
            }
        });
        findViewById(R.id.btnSettings).setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) {
                startActivity(new Intent(MainActivity.this, SettingsActivity.class));
            }
        });
    }

    @Override
    protected void onResume() {
        super.onResume();
        try {
            reload();
        } catch (Throwable t) {
            DebugUi.showFatal(this, "加载连接列表失败", t);
        }
    }

    private void reload() {
        connections = store.list();
        adapter.notifyDataSetChanged();
    }

    private void connectTo(Store.Connection con) {
        DebugLog.d("点击连接: " + con.name + " -> " + con.host + ":" + con.port + " (id=" + con.id + ")");
        if (con.host == null || con.host.trim().isEmpty()) {
            ToastHelper.show(this, R.string.err_no_host);
            return;
        }
        store.touch(con);
        Intent it = new Intent(this, DesktopActivity.class);
        it.putExtra("id", con.id);
        DebugLog.d("启动会话页");
        startActivity(it);
    }

    private void showActions(final int position) {
        final Store.Connection con = connections.get(position);
        new AlertDialog.Builder(this)
                .setTitle(con.name)
                .setItems(new CharSequence[]{
                        getString(R.string.action_edit),
                        getString(R.string.action_duplicate),
                        getString(R.string.action_delete)
                }, new DialogInterface.OnClickListener() {
                    public void onClick(DialogInterface d, int which) {
                        if (which == 0) {
                            Intent it = new Intent(MainActivity.this, ConnectionEditor.class);
                            it.putExtra("id", con.id);
                            startActivityForResult(it, 100);
                        } else if (which == 1) {
                            Store.Connection copy = new Store.Connection();
                            copyFrom(con, copy);
                            copy.name = con.name + " - 副本";
                            copy.id = -1;
                            store.save(copy);
                            reload();
                        } else {
                            new AlertDialog.Builder(MainActivity.this)
                                    .setMessage(getString(R.string.confirm_delete, con.name))
                                    .setPositiveButton(android.R.string.ok, new DialogInterface.OnClickListener() {
                                        public void onClick(DialogInterface dd, int w) {
                                            store.delete(con.id);
                                            reload();
                                        }
                                    })
                                    .setNegativeButton(android.R.string.cancel, null)
                                    .show();
                        }
                    }
                })
                .show();
    }

    private static void copyFrom(Store.Connection src, Store.Connection dst) {
        dst.name = src.name;
        dst.host = src.host;
        dst.port = src.port;
        dst.username = src.username;
        dst.password = src.password;
        dst.domain = src.domain;
        dst.width = src.width;
        dst.height = src.height;
        dst.colorDepth = src.colorDepth;
        dst.securityMode = src.securityMode;
        dst.disableWallpaper = src.disableWallpaper;
        dst.disableFullWindowDrag = src.disableFullWindowDrag;
        dst.disableMenuAnimations = src.disableMenuAnimations;
        dst.disableTheming = src.disableTheming;
        dst.enableFontSmoothing = src.enableFontSmoothing;
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode == 100) reload();
    }

    private final class ConnectionAdapter extends BaseAdapter {
        public int getCount() { return connections.size(); }

        public Object getItem(int position) { return connections.get(position); }

        public long getItemId(int position) { return connections.get(position).id; }

        public View getView(int position, View convertView, ViewGroup parent) {
            View v = convertView;
            if (v == null) {
                v = getLayoutInflater().inflate(R.layout.row_connection, parent, false);
            }
            Store.Connection con = connections.get(position);
            TextView name = (TextView) v.findViewById(R.id.rowName);
            TextView host = (TextView) v.findViewById(R.id.rowHost);
            name.setText(con.name);
            host.setText(con.host + ":" + con.port + "  " + con.username);
            return v;
        }
    }
}
