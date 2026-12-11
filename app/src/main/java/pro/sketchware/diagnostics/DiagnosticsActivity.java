package pro.sketchware.diagnostics;

import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.graphics.Typeface;
import android.os.Bundle;
import android.view.LayoutInflater;
import android.view.Menu;
import android.view.MenuItem;
import android.view.View;
import android.view.ViewGroup;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import androidx.annotation.NonNull;
import androidx.appcompat.app.AppCompatActivity;
import androidx.appcompat.widget.Toolbar;
import androidx.recyclerview.widget.LinearLayoutManager;
import androidx.recyclerview.widget.RecyclerView;

import com.google.android.material.button.MaterialButtonToggleGroup;
import com.google.android.material.color.MaterialColors;
import com.google.android.material.dialog.MaterialAlertDialogBuilder;

import java.util.ArrayList;
import java.util.List;

import pro.sketchware.R;
import pro.sketchware.ai.AiChatActivity;

public class DiagnosticsActivity extends AppCompatActivity {

    private final List<Diagnostics.Entry> all = new ArrayList<>();
    private final List<Diagnostics.Entry> shown = new ArrayList<>();
    private String filter = null; // null = all
    private Adapter adapter;
    private TextView emptyView;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_diagnostics);

        Toolbar toolbar = findViewById(R.id.toolbar);
        setSupportActionBar(toolbar);
        if (getSupportActionBar() != null) {
            getSupportActionBar().setTitle("Diagnostics");
            getSupportActionBar().setDisplayHomeAsUpEnabled(true);
        }
        toolbar.setNavigationOnClickListener(v -> finish());

        emptyView = findViewById(R.id.empty_view);
        RecyclerView list = findViewById(R.id.list);
        list.setLayoutManager(new LinearLayoutManager(this));
        adapter = new Adapter();
        list.setAdapter(adapter);

        MaterialButtonToggleGroup group = findViewById(R.id.filter_group);
        group.addOnButtonCheckedListener((g, id, checked) -> {
            if (!checked) return;
            if (id == R.id.filter_crash) filter = Diagnostics.CRASH;
            else if (id == R.id.filter_error) filter = Diagnostics.ERROR;
            else if (id == R.id.filter_build) filter = Diagnostics.BUILD;
            else filter = null;
            applyFilter();
        });
    }

    @Override
    protected void onResume() {
        super.onResume();
        reload();
    }

    private void reload() {
        all.clear();
        all.addAll(Diagnostics.load(this));
        applyFilter();
    }

    private void applyFilter() {
        shown.clear();
        for (Diagnostics.Entry e : all) {
            // "Errors" also shows warnings
            boolean match = filter == null || filter.equals(e.type)
                    || (Diagnostics.ERROR.equals(filter) && Diagnostics.WARNING.equals(e.type));
            if (match) shown.add(e);
        }
        adapter.notifyDataSetChanged();
        emptyView.setVisibility(shown.isEmpty() ? View.VISIBLE : View.GONE);
        if (getSupportActionBar() != null) {
            getSupportActionBar().setSubtitle(all.isEmpty() ? null : all.size() + " logged");
        }
    }

    @Override
    public boolean onCreateOptionsMenu(Menu menu) {
        getMenuInflater().inflate(R.menu.menu_diagnostics, menu);
        return true;
    }

    @Override
    public boolean onOptionsItemSelected(@NonNull MenuItem item) {
        int id = item.getItemId();
        if (id == R.id.action_diag_clear) {
            new MaterialAlertDialogBuilder(this)
                    .setTitle("Clear all?")
                    .setMessage("Deletes every logged crash and error.")
                    .setPositiveButton("Clear", (d, w) -> {
                        Diagnostics.clear(this);
                        reload();
                    })
                    .setNegativeButton("Cancel", null)
                    .show();
            return true;
        } else if (id == R.id.action_diag_copy_all) {
            if (shown.isEmpty()) return true;
            StringBuilder sb = new StringBuilder();
            for (Diagnostics.Entry e : shown) {
                if (sb.length() > 0) sb.append("\n----------------------------------------\n\n");
                sb.append(Diagnostics.report(this, e));
            }
            copy(sb.toString());
            return true;
        } else if (id == R.id.action_diag_test) {
            Diagnostics.error("Diagnostics", "Test error (everything is fine)",
                    new IllegalStateException("This is a test entry to check that logging works"));
            reload();
            return true;
        }
        return super.onOptionsItemSelected(item);
    }

    private void showDetail(Diagnostics.Entry e) {
        String report = Diagnostics.report(this, e);
        TextView tv = new TextView(this);
        tv.setText(report);
        tv.setTextIsSelectable(true);
        tv.setTypeface(Typeface.MONOSPACE);
        tv.setTextSize(12);
        int pad = (int) (20 * getResources().getDisplayMetrics().density);
        tv.setPadding(pad, pad / 2, pad, 0);
        ScrollView sv = new ScrollView(this);
        sv.addView(tv);

        new MaterialAlertDialogBuilder(this)
                .setTitle(e.type + " · " + e.feature)
                .setView(sv)
                .setPositiveButton("Copy", (d, w) -> copy(report))
                .setNeutralButton("Ask AI", (d, w) -> {
                    Intent i = new Intent(this, AiChatActivity.class);
                    i.putExtra(AiChatActivity.EXTRA_PREFILL,
                            "This error happened inside the Sketchware AI app (a fork of Sketchware Pro). "
                                    + "Explain what went wrong and how to fix it in the app's source code.\n\n"
                                    + report);
                    startActivity(i);
                })
                .setNegativeButton("Delete", (d, w) -> {
                    Diagnostics.delete(this, e.time);
                    reload();
                })
                .show();
    }

    private void copy(String text) {
        ClipboardManager cm = (ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
        cm.setPrimaryClip(ClipData.newPlainText("Diagnostics", text));
        Toast.makeText(this, "Copied", Toast.LENGTH_SHORT).show();
    }

    private class Adapter extends RecyclerView.Adapter<Adapter.Holder> {

        class Holder extends RecyclerView.ViewHolder {
            final TextView title;
            final TextView message;

            Holder(View v) {
                super(v);
                title = v.findViewById(R.id.title);
                message = v.findViewById(R.id.message);
            }
        }

        @NonNull
        @Override
        public Holder onCreateViewHolder(@NonNull ViewGroup parent, int viewType) {
            return new Holder(LayoutInflater.from(parent.getContext())
                    .inflate(R.layout.item_diagnostic, parent, false));
        }

        @Override
        public void onBindViewHolder(@NonNull Holder h, int position) {
            Diagnostics.Entry e = shown.get(position);
            String icon;
            switch (e.type) {
                case Diagnostics.CRASH:
                    icon = "💥";
                    break;
                case Diagnostics.BUILD:
                    icon = "🔨";
                    break;
                case Diagnostics.WARNING:
                    icon = "⚠️";
                    break;
                default:
                    icon = "❌";
                    break;
            }
            h.title.setText(icon + " " + e.feature + " · " + Diagnostics.formatTime(e.time));
            h.title.setTextColor(MaterialColors.getColor(h.title,
                    Diagnostics.CRASH.equals(e.type) ? R.attr.colorError : R.attr.colorOnSurface));
            h.message.setText(e.message);
            h.itemView.setOnClickListener(v -> showDetail(e));
        }

        @Override
        public int getItemCount() {
            return shown.size();
        }
    }
}
