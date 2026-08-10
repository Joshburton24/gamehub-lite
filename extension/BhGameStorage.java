package com.xj.winemu.sidebar;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Context;
import android.content.ContextWrapper;
import android.content.Intent;
import android.content.SharedPreferences;
import android.os.Environment;
import android.os.StatFs;
import android.view.View;
import android.widget.TextView;
import android.widget.Toast;

import java.io.File;
import java.lang.reflect.Method;
import java.util.Locale;

/**
 * Stores the user-selected game root and routes GameHub's local game folders
 * plus new Steam payloads there. Steam runtime metadata remains internal.
 */
public final class BhGameStorage {
    private static final String PREFS = "gamehub_lite_storage";
    private static final String KEY_LOCATION = "default_game_location";
    private static final String KEY_CUSTOM_PATH = "custom_game_path";
    private static final String INTERNAL = "internal";
    private static final String SD_CARD = "sd_card";
    private static final String CUSTOM = "custom";
    private static final int STORAGE_ROW_CONTENT_TYPE = 1;

    private BhGameStorage() {}

    /** Called from SteamFilePaths.l(). */
    public static String getSteamCommonPath() {
        Context context = currentApplication();
        if (context == null) return "";
        File root = selectedGameRoot(context);
        File common = CUSTOM.equals(selectedLocation(context))
                ? new File(root, "Steam/steamapps/common")
                : buildCommonDir(root, SD_CARD.equals(selectedLocation(context)));
        common.mkdirs();
        return safePath(common);
    }

    /** Used by GameHub's local game, emulator, and available-space paths. */
    public static String getGameFilesRoot() {
        Context context = currentApplication();
        if (context == null) return "";
        File root = selectedGameRoot(context);
        root.mkdirs();
        return safePath(root);
    }

    /** Keeps a paused or existing install on its recorded volume. */
    public static String resolveCommonPath(String existingGamePath) {
        Context context = currentApplication();
        if (context == null || existingGamePath == null || existingGamePath.isEmpty()) {
            return getSteamCommonPath();
        }
        File existing = new File(existingGamePath);
        String path = safePath(existing);
        if (isManagedGamePath(path)) {
            File parent = existing.getParentFile();
            return parent == null ? getSteamCommonPath() : safePath(parent);
        }
        return getSteamCommonPath();
    }

    /** Prevents GameHub's legacy-path migrator from moving valid installs. */
    public static boolean isManagedGamePath(String path) {
        Context context = currentApplication();
        if (context == null || path == null || path.isEmpty()) return false;
        String candidate = safePath(new File(path));
        if (isAtOrBelow(candidate, buildCommonDir(context.getFilesDir(), false))) return true;
        File removable = removableFilesDir(context);
        if (removable != null && isAtOrBelow(candidate, buildCommonDir(removable, true))) return true;
        File custom = customRoot(context);
        return custom != null && isAtOrBelow(candidate, new File(custom, "Steam/steamapps/common"));
    }

    /** Called after GameHub binds a settings jump row. */
    public static void bindSettingRow(final View row, Object entity) {
        if (row == null || entity == null || contentType(entity) != STORAGE_ROW_CONTENT_TYPE) return;
        final Context context = row.getContext();
        TextView title = textView(row, "tv_title");
        TextView content = textView(row, "tv_content");
        TextView subContent = textView(row, "tv_sub_content");
        if (title != null) title.setText("Default game location");
        if (content != null) content.setText(selectedLabel(context));
        if (subContent != null) subContent.setVisibility(View.GONE);
        row.setContentDescription("Default game location, " + selectedLabel(context));
        row.setOnClickListener(v -> showLocationChooser(v, content));
    }

    static void saveCustomLocation(Context context, String path) {
        File root = path == null ? null : new File(path);
        if (root == null || !root.mkdirs() && !root.isDirectory()) return;
        preferences(context).edit()
                .putString(KEY_LOCATION, CUSTOM)
                .putString(KEY_CUSTOM_PATH, safePath(root))
                .apply();
        refreshGameFilePaths(context);
    }

    private static void showLocationChooser(final View row, final TextView content) {
        final Context context = row.getContext();
        final File removable = removableFilesDir(context);
        final boolean hasSd = removable != null;
        final String[] choices = new String[] {
                "Internal storage (" + availableSpace(internalGameRoot(context)) + ")",
                hasSd ? "microSD app folder (" + availableSpace(removable) + ")"
                        : "microSD app folder (not available)",
                "Choose a specific folder…"
        };
        String location = selectedLocation(context);
        final int checked = SD_CARD.equals(location) && hasSd ? 1 : INTERNAL.equals(location) ? 0 : -1;
        new AlertDialog.Builder(context)
                .setTitle("Default game location")
                .setSingleChoiceItems(choices, checked, (dialog, which) -> {
                    if (which == 2) {
                        Activity activity = findActivity(context);
                        if (activity == null) {
                            Toast.makeText(context, "Unable to open the folder picker", Toast.LENGTH_SHORT).show();
                        } else {
                            activity.startActivity(new Intent(activity, BhStoragePickerActivity.class));
                        }
                        dialog.dismiss();
                        return;
                    }
                    if (which == 1 && !hasSd) {
                        Toast.makeText(context, "No writable microSD was found", Toast.LENGTH_SHORT).show();
                        return;
                    }
                    preferences(context).edit().putString(KEY_LOCATION,
                            which == 1 ? SD_CARD : INTERNAL).apply();
                    refreshGameFilePaths(context);
                    updateLocationRow(row, content, context);
                    Toast.makeText(context, "New game files will use " + selectedLabel(context),
                            Toast.LENGTH_SHORT).show();
                    dialog.dismiss();
                })
                .setNegativeButton("Cancel", null)
                .show();
    }

    private static void updateLocationRow(View row, TextView content, Context context) {
        String label = selectedLabel(context);
        if (content != null) content.setText(label);
        row.setContentDescription("Default game location, " + label);
    }

    private static File selectedGameRoot(Context context) {
        if (CUSTOM.equals(selectedLocation(context))) {
            File custom = customRoot(context);
            if (custom != null) return custom;
        }
        if (SD_CARD.equals(selectedLocation(context))) {
            File removable = removableFilesDir(context);
            if (removable != null) return removable;
        }
        return internalGameRoot(context);
    }

    private static File internalGameRoot(Context context) {
        File root = context.getExternalFilesDir(null);
        return root == null ? context.getFilesDir() : root;
    }

    private static File customRoot(Context context) {
        String path = preferences(context).getString(KEY_CUSTOM_PATH, "");
        if (path == null || path.isEmpty()) return null;
        File root = new File(path);
        return root.isDirectory() && root.canWrite() ? root : null;
    }

    private static String selectedLabel(Context context) {
        String location = selectedLocation(context);
        if (CUSTOM.equals(location)) {
            File custom = customRoot(context);
            return custom == null ? "Choose a folder" : "Folder: " + custom.getName();
        }
        return SD_CARD.equals(location) && removableFilesDir(context) != null
                ? "microSD" : "Internal storage";
    }

    private static String selectedLocation(Context context) {
        return preferences(context).getString(KEY_LOCATION, INTERNAL);
    }

    private static SharedPreferences preferences(Context context) {
        return context.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    private static File buildCommonDir(File root, boolean external) {
        return new File(root, external ? "SteamGame/Steam/steamapps/common" : "Steam/steamapps/common");
    }

    private static File removableFilesDir(Context context) {
        try {
            File[] dirs = context.getExternalFilesDirs(null);
            if (dirs == null) return null;
            for (File dir : dirs) {
                if (dir != null && Environment.isExternalStorageRemovable(dir)
                        && Environment.MEDIA_MOUNTED.equals(Environment.getExternalStorageState(dir))) {
                    dir.mkdirs();
                    if (dir.canWrite()) return dir;
                }
            }
        } catch (Throwable ignored) {}
        return null;
    }

    private static void refreshGameFilePaths(Context context) {
        try {
            Class<?> type = Class.forName("com.xj.common.utils.FilePathManager");
            type.getMethod("c", Context.class).invoke(null, context.getApplicationContext());
        } catch (Throwable ignored) {}
    }

    private static Activity findActivity(Context context) {
        while (context instanceof ContextWrapper) {
            if (context instanceof Activity) return (Activity) context;
            Context base = ((ContextWrapper) context).getBaseContext();
            if (base == context) break;
            context = base;
        }
        return context instanceof Activity ? (Activity) context : null;
    }

    private static boolean isAtOrBelow(String candidate, File root) {
        String base = safePath(root);
        return candidate.equals(base) || candidate.startsWith(base + File.separator);
    }

    private static String safePath(File file) {
        try { return file.getCanonicalPath(); }
        catch (Exception ignored) { return file.getAbsolutePath(); }
    }

    private static String availableSpace(File dir) {
        try {
            long bytes = new StatFs(dir.getAbsolutePath()).getAvailableBytes();
            return String.format(Locale.US, "%,.0f GB available", bytes / 1_000_000_000.0);
        } catch (Throwable ignored) { return "space unavailable"; }
    }

    private static int contentType(Object entity) {
        try {
            Method method = entity.getClass().getMethod("getContentType");
            Object value = method.invoke(entity);
            return value instanceof Number ? ((Number) value).intValue() : -1;
        } catch (Throwable ignored) { return -1; }
    }

    private static TextView textView(View root, String name) {
        int id = root.getResources().getIdentifier(name, "id", root.getContext().getPackageName());
        View view = id == 0 ? null : root.findViewById(id);
        return view instanceof TextView ? (TextView) view : null;
    }

    private static Context currentApplication() {
        try {
            Class<?> activityThread = Class.forName("android.app.ActivityThread");
            Object context = activityThread.getMethod("currentApplication").invoke(null);
            if (context instanceof Context) return (Context) context;
        } catch (Throwable ignored) {}
        return null;
    }
}
