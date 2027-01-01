package com.literdp.client;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.DialogInterface;
import android.content.Intent;
import android.os.Bundle;
import android.view.View;
import android.view.ViewGroup;
import android.widget.BaseAdapter;
import android.widget.Button;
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
        findViewById(R.id.btnSort).setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) {
                showSortDialog();
            }
        });
        findViewById(R.id.btnSettings).setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) {
                startActivity(new Intent(MainActivity.this, SettingsActivity.class));
            }
        });
    }

    /** 选择电脑列表排序方式: 最近使用 / 名称 / 地址 / 手动排序。 */
    private void showSortDialog() {
        final int current = Prefs.getConnectionSortMode(this);
        new AlertDialog.Builder(this)
                .setTitle("电脑列表排序")
                .setSingleChoiceItems(Store.SORT_NAMES, current, new DialogInterface.OnClickListener() {
                    public void onClick(DialogInterface d, int which) {
                        if (which == Store.SORT_MANUAL && current != Store.SORT_MANUAL) {
                            // 切到手动排序时, 保留当前看到的顺序作为手动顺序
                            store.saveManualOrder(connections);
                        }
                        Prefs.setConnectionSortMode(MainActivity.this, which);
                        d.dismiss();
                        reload();
                    }
                })
                .setNegativeButton(android.R.string.cancel, null)
                .show();
    }

    @Override
    protected void onResume() {
        super.onResume();
        try {
            reload();
            ensureDebugServer();
            Updater.autoCheck(this);
        } catch (Throwable t) {
            DebugUi.showFatal(this, "加载连接列表失败", t);
        }
    }

    /** 确保调试服务在运行, 并在列表页底部显示其地址。 */
    private void ensureDebugServer() {
        try {
            if (Prefs.getDebugServerOn(this) && !DebugServer.isRunning()) {
                DebugServer.apply(this);
            }
            TextView tv = (TextView) findViewById(R.id.tvDebugStatus);
            if (tv == null) return;
            if (!Prefs.getDebugServerOn(this)) {
                tv.setText(R.string.debug_status_off);
            } else if (DebugServer.isRunning()) {
                tv.setText(getString(R.string.debug_status_on, DebugServer.listenAddresses()));
            } else {
                tv.setText(R.string.debug_status_failed);
            }
        } catch (Throwable t) {
            DebugLog.e("调试服务状态刷新失败", t);
        }
    }

    private void reload() {
        int mode = Prefs.getConnectionSortMode(this);
        connections = store.list();
        Store.sort(connections, mode);
        Button sortBtn = (Button) findViewById(R.id.btnSort);
        if (sortBtn != null) sortBtn.setText("排序: " + Store.sortName(mode));
        adapter.notifyDataSetChanged();
    }

    private void connectTo(Store.Connection con) {
        DebugLog.d("点击连接: " + con.name + " -> " + con.host + ":" + con.port + " (id=" + con.id + ")");
        if (con.host == null || con.host.trim().isEmpty()) {
            ToastHelper.show(this, R.string.err_no_host);
            return;
        }
        // 不再关闭其它后台会话: 所有最小化的连接都会保持, 方便在多台电脑之间秒级切换
        if (SessionHolder.isActive(con.id)) {
            DebugLog.d("返回到后台保持中的会话 id=" + con.id);
        } else {
            store.touch(con);
            DebugLog.d("启动新会话页 id=" + con.id + " (当前后台会话数=" + SessionHolder.count() + ")");
        }
        Intent it = new Intent(this, DesktopActivity.class);
        it.putExtra("id", con.id);
        startActivity(it);
    }

    private void showActions(final int position) {
        final Store.Connection con = connections.get(position);
        final boolean isActive = SessionHolder.isActive(con.id);
        final boolean manual = Prefs.getConnectionSortMode(this) == Store.SORT_MANUAL;
        final java.util.List<CharSequence> labels = new java.util.ArrayList<CharSequence>();
        final java.util.List<Integer> actions = new java.util.ArrayList<Integer>();
        // action: 0 上移, 1 下移, 2 编辑, 3 复制, 4 断开, 5 删除
        if (manual) {
            labels.add("上移");
            actions.add(0);
            labels.add("下移");
            actions.add(1);
        }
        labels.add(getString(R.string.action_edit));
        actions.add(2);
        labels.add(getString(R.string.action_duplicate));
        actions.add(3);
        if (isActive) {
            labels.add("断开连接");
            actions.add(4);
        }
        labels.add(getString(R.string.action_delete));
        actions.add(5);
        new AlertDialog.Builder(this)
                .setTitle(con.name)
                .setItems(labels.toArray(new CharSequence[0]), new DialogInterface.OnClickListener() {
                    public void onClick(DialogInterface d, int which) {
                        int action = actions.get(which);
                        if (action == 0 || action == 1) {
                            int target = position + (action == 0 ? -1 : 1);
                            if (target < 0 || target >= connections.size()) {
                                ToastHelper.show(MainActivity.this, action == 0 ? "已经在最上面了" : "已经在最下面了");
                                return;
                            }
                            java.util.Collections.swap(connections, position, target);
                            store.saveManualOrder(connections);
                            reload();
                        } else if (action == 2) {
                            Intent it = new Intent(MainActivity.this, ConnectionEditor.class);
                            it.putExtra("id", con.id);
                            startActivityForResult(it, 100);
                        } else if (action == 3) {
                            Store.Connection copy = new Store.Connection();
                            copyFrom(con, copy);
                            copy.name = con.name + " - 副本";
                            copy.id = -1;
                            store.save(copy);
                            reload();
                        } else if (action == 4) {
                            SessionHolder.close(con.id, "已断开");
                            reload();
                        } else {
                            new AlertDialog.Builder(MainActivity.this)
                                    .setMessage(getString(R.string.confirm_delete, con.name))
                                    .setPositiveButton(android.R.string.ok, new DialogInterface.OnClickListener() {
                                        public void onClick(DialogInterface dd, int w) {
                                            SessionHolder.close(con.id, "已删除");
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
            final Store.Connection con = connections.get(position);
            TextView name = (TextView) v.findViewById(R.id.rowName);
            TextView host = (TextView) v.findViewById(R.id.rowHost);
            final boolean active = SessionHolder.isActive(con.id);
            name.setText(active ? con.name + "  ● 连接中" : con.name);
            name.setTextColor(active ? 0xFF1A8A3A : 0xFF1A1C1E);
            host.setText((active ? "已最小化，连接保持中 —— 点击返回\n" : "")
                    + con.host + ":" + con.port + "  " + con.username);
            // 遥控器: 行内有可聚焦按钮时列表项点击不再触发, 这里给整行和“连接”按钮都绑定点击
            View.OnClickListener click = new View.OnClickListener() {
                public void onClick(View x) {
                    connectTo(con);
                }
            };
            android.widget.Button bc = (android.widget.Button) v.findViewById(R.id.btnRowConnect);
            bc.setText(active ? "返回" : getString(R.string.connect));
            bc.setOnClickListener(click);
            v.findViewById(R.id.btnRowEdit).setOnClickListener(new View.OnClickListener() {
                public void onClick(View x) {
                    Intent it = new Intent(MainActivity.this, ConnectionEditor.class);
                    it.putExtra("id", con.id);
                    startActivityForResult(it, 100);
                }
            });
            v.setOnClickListener(click);
            return v;
        }
    }
}
