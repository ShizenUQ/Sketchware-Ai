package pro.sketchware.ai;

import android.content.Intent;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.provider.Settings;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.widget.ImageButton;
import android.widget.ImageView;
import android.widget.PopupMenu;
import android.widget.TextView;
import android.widget.Toast;

import androidx.activity.result.ActivityResultLauncher;
import androidx.activity.result.contract.ActivityResultContracts;
import androidx.annotation.NonNull;
import androidx.core.splashscreen.SplashScreen;
import androidx.recyclerview.widget.LinearLayoutManager;
import androidx.recyclerview.widget.RecyclerView;

import com.besome.sketch.design.DesignActivity;
import com.besome.sketch.lib.base.BasePermissionAppCompatActivity;
import com.besome.sketch.projects.MyProjectSettingActivity;
import com.bumptech.glide.Glide;
import com.bumptech.glide.signature.ObjectKey;
import com.google.android.material.dialog.MaterialAlertDialogBuilder;
import com.google.android.material.floatingactionbutton.ExtendedFloatingActionButton;

import java.io.File;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import a.a.a.MapUtils;
import a.a.a.lC;
import a.a.a.wq;
import mod.hey.studios.project.ProjectTracker;
import pro.sketchware.R;
import pro.sketchware.diagnostics.DiagnosticsActivity;

/** The app's home screen: your AI apps, a "New app" button and the AI settings. */
public class AiHomeActivity extends BasePermissionAppCompatActivity {
    private static final int REQ_STORAGE = 9501;

    private final ExecutorService io = Executors.newSingleThreadExecutor();
    private final List<HashMap<String, Object>> projects = new ArrayList<>();
    private RecyclerView list;
    private View empty;
    private Adapter adapter;
    private int generation;

    private final ActivityResultLauncher<Intent> createLauncher = registerForActivityResult(
            new ActivityResultContracts.StartActivityForResult(), result -> {
                Intent data = result.getData();
                if (result.getResultCode() != RESULT_OK || data == null) return;
                String scId = data.getStringExtra("sc_id");
                if (scId == null) return;
                if (data.getBooleanExtra("is_new", false)) {
                    makeAiAndOpen(scId);
                } else {
                    refresh();
                }
            });

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        SplashScreen.installSplashScreen(this);
        super.onCreate(savedInstanceState);
        enableEdgeToEdgeNoContrast();
        setContentView(R.layout.activity_ai_home);

        View root = findViewById(R.id.home_root);
        androidx.core.view.ViewCompat.setOnApplyWindowInsetsListener(root, (v, insets) -> {
            androidx.core.graphics.Insets bars = insets.getInsets(
                    androidx.core.view.WindowInsetsCompat.Type.systemBars());
            v.setPadding(bars.left, bars.top, bars.right, bars.bottom);
            return insets;
        });

        list = findViewById(R.id.home_list);
        empty = findViewById(R.id.home_empty);
        adapter = new Adapter();
        list.setLayoutManager(new LinearLayoutManager(this));
        list.setAdapter(adapter);

        ExtendedFloatingActionButton fab = findViewById(R.id.home_new);
        fab.setOnClickListener(v -> {
            if (!isStoragePermissionGranted()) {
                requestStoragePermission(REQ_STORAGE);
                return;
            }
            Intent i = new Intent(this, MyProjectSettingActivity.class);
            i.setFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP);
            createLauncher.launch(i);
        });
        findViewById(R.id.home_ai_settings).setOnClickListener(v ->
                startActivity(new Intent(this, AiSettingsActivity.class)));
        View more = findViewById(R.id.home_more);
        more.setOnClickListener(v -> {
            PopupMenu pm = new PopupMenu(this, more);
            pm.getMenu().add(0, 1, 0, "Crash & error reports");
            pm.setOnMenuItemClickListener(item -> {
                startActivity(new Intent(this, DiagnosticsActivity.class));
                return true;
            });
            pm.show();
        });

        if (!isStoragePermissionGranted()) {
            new MaterialAlertDialogBuilder(this)
                    .setTitle("Storage access")
                    .setMessage("Your apps are stored on your phone's storage, so this app needs access to it.")
                    .setPositiveButton("OK", (d, w) -> requestStoragePermission(REQ_STORAGE))
                    .show();
        } else {
            allFilesAccessCheck();
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        pro.sketchware.diagnostics.Diagnostics.showCrashNoticeIfNeeded(this);
        refresh();
    }

    private void allFilesAccessCheck() {
        if (Build.VERSION.SDK_INT > 29 && !Environment.isExternalStorageManager()) {
            File optOut = new File(getFilesDir(), ".skip_all_files_access_notice");
            if (optOut.exists()) return;
            new MaterialAlertDialogBuilder(this)
                    .setTitle("All files access")
                    .setMessage("Android 11+ needs “All files access” for the app to build projects. Open settings to allow it.")
                    .setPositiveButton("Settings", (d, w) -> pro.sketchware.utility.FileUtil.requestAllFilesAccessPermission(this))
                    .setNegativeButton("Skip", null)
                    .show();
        }
    }

    @Override
    public void g(int i) {
        if (i == REQ_STORAGE) {
            allFilesAccessCheck();
            refresh();
        }
    }

    @Override
    public void h(int i) {
        Intent intent = new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS);
        intent.setData(Uri.parse("package:" + getApplicationContext().getPackageName()));
        startActivity(intent);
    }

    @Override
    public void l() {
    }

    @Override
    public void m() {
    }

    private void refresh() {
        if (!isStoragePermissionGranted()) return;
        final int gen = ++generation;
        io.execute(() -> {
            List<HashMap<String, Object>> loaded = lC.a();
            loaded.sort((a, b) -> {
                try {
                    return Integer.compare(Integer.parseInt(MapUtils.c(b, "sc_id")), Integer.parseInt(MapUtils.c(a, "sc_id")));
                } catch (Exception e) {
                    return 0;
                }
            });
            runOnUiThread(() -> {
                if (isFinishing() || gen != generation) return;
                projects.clear();
                projects.addAll(loaded);
                adapter.notifyDataSetChanged();
                empty.setVisibility(projects.isEmpty() ? View.VISIBLE : View.GONE);
                list.setVisibility(projects.isEmpty() ? View.GONE : View.VISIBLE);
            });
        });
    }

    /** New project -> turn it into an AI project (background) -> open it on the chat. */
    private void makeAiAndOpen(String scId) {
        Toast.makeText(this, "Setting up your AI project…", Toast.LENGTH_SHORT).show();
        io.execute(() -> {
            String err = null;
            try {
                AiProject p = new AiProject(scId);
                if (!p.isAiProject()) p.convert(getApplicationContext());
            } catch (Exception e) {
                err = e.getMessage();
            }
            final String fail = err;
            runOnUiThread(() -> {
                if (isFinishing()) return;
                if (fail != null) {
                    Toast.makeText(this, "Couldn't set up the AI project: " + fail, Toast.LENGTH_LONG).show();
                }
                openProject(scId);
            });
        });
    }

    private void openProject(String scId) {
        if (!isStoragePermissionGranted()) {
            requestStoragePermission(REQ_STORAGE);
            return;
        }
        Intent intent = new Intent(this, DesignActivity.class);
        ProjectTracker.setScId(scId);
        intent.putExtra("sc_id", scId);
        intent.setFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP);
        startActivity(intent);
    }

    private void confirmDelete(HashMap<String, Object> p) {
        String scId = MapUtils.c(p, "sc_id");
        new MaterialAlertDialogBuilder(this)
                .setTitle("Delete this app?")
                .setMessage("“" + MapUtils.c(p, "my_ws_name") + "” and all its files will be deleted. This can't be undone.")
                .setPositiveButton("Delete", (d, w) -> io.execute(() -> {
                    lC.a(this, scId);
                    runOnUiThread(this::refresh);
                }))
                .setNegativeButton("Cancel", null)
                .show();
    }

    private void editProject(HashMap<String, Object> p) {
        Intent intent = new Intent(this, MyProjectSettingActivity.class);
        intent.setFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP);
        intent.putExtra("sc_id", MapUtils.c(p, "sc_id"));
        intent.putExtra("is_update", true);
        createLauncher.launch(intent);
    }

    private class Adapter extends RecyclerView.Adapter<Adapter.Holder> {
        class Holder extends RecyclerView.ViewHolder {
            final ImageView icon;
            final TextView name, sub, tag;
            final ImageButton menu;

            Holder(View v) {
                super(v);
                icon = v.findViewById(R.id.proj_icon);
                name = v.findViewById(R.id.proj_name);
                sub = v.findViewById(R.id.proj_sub);
                tag = v.findViewById(R.id.proj_tag);
                menu = v.findViewById(R.id.proj_menu);
            }
        }

        @NonNull
        @Override
        public Holder onCreateViewHolder(@NonNull ViewGroup parent, int viewType) {
            return new Holder(LayoutInflater.from(parent.getContext()).inflate(R.layout.item_ai_project, parent, false));
        }

        @Override
        public void onBindViewHolder(@NonNull Holder h, int position) {
            HashMap<String, Object> p = projects.get(position);
            String scId = MapUtils.c(p, "sc_id");
            h.name.setText(MapUtils.c(p, "my_ws_name"));
            String app = MapUtils.c(p, "my_app_name");
            String pkg = MapUtils.c(p, "my_sc_pkg_name");
            h.sub.setText(app.isEmpty() ? pkg : app + " · " + pkg);
            boolean ai = new AiProject(scId).isAiProject();
            h.tag.setText(ai ? "AI project" : "Block project");

            h.icon.setImageResource(R.drawable.default_icon);
            if (MapUtils.a(p, "custom_icon")) {
                File icon = new File(wq.e() + File.separator + scId, "icon.png");
                if (icon.exists()) {
                    Glide.with(AiHomeActivity.this).load(icon).signature(new ObjectKey(icon.lastModified()))
                            .placeholder(R.drawable.default_icon).error(R.drawable.default_icon).into(h.icon);
                }
            }
            h.itemView.setOnClickListener(v -> openProject(scId));
            h.menu.setOnClickListener(v -> {
                PopupMenu pm = new PopupMenu(AiHomeActivity.this, h.menu);
                pm.getMenu().add(0, 1, 0, "Open");
                pm.getMenu().add(0, 2, 1, "App name, package & icon");
                pm.getMenu().add(0, 3, 2, "Delete");
                pm.setOnMenuItemClickListener(item -> {
                    if (item.getItemId() == 1) openProject(scId);
                    else if (item.getItemId() == 2) editProject(p);
                    else confirmDelete(p);
                    return true;
                });
                pm.show();
            });
        }

        @Override
        public int getItemCount() {
            return projects.size();
        }
    }
}
