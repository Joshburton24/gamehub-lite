package com.xj.winemu.sidebar;

import android.app.Activity;
import android.content.Intent;
import android.net.Uri;
import android.os.Bundle;
import android.provider.DocumentsContract;
import android.widget.Toast;

import java.io.File;

/** Receives the Android system folder-picker result for the storage setting. */
public final class BhStoragePickerActivity extends Activity {
    private static final int REQUEST_FOLDER = 7301;

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT_TREE)
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                .addFlags(Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
                .addFlags(Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION)
                .addFlags(Intent.FLAG_GRANT_PREFIX_URI_PERMISSION);
        startActivityForResult(intent, REQUEST_FOLDER);
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode != REQUEST_FOLDER || resultCode != RESULT_OK || data == null || data.getData() == null) {
            finish();
            return;
        }
        Uri uri = data.getData();
        try {
            int flags = data.getFlags() & (Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_WRITE_URI_PERMISSION);
            getContentResolver().takePersistableUriPermission(uri, flags);
        } catch (Throwable ignored) {}

        String path = localPath(uri);
        if (path == null) {
            Toast.makeText(this, "Choose a folder on Internal storage or microSD", Toast.LENGTH_LONG).show();
        } else {
            BhGameStorage.saveCustomLocation(this, path);
            Toast.makeText(this, "New game files will use " + path, Toast.LENGTH_LONG).show();
        }
        finish();
    }

    private static String localPath(Uri uri) {
        try {
            if (!"com.android.externalstorage.documents".equals(uri.getAuthority())) return null;
            String id = DocumentsContract.getTreeDocumentId(uri);
            int split = id.indexOf(':');
            if (split < 0) return null;
            String volume = id.substring(0, split);
            String relative = id.substring(split + 1);
            File root = "primary".equalsIgnoreCase(volume)
                    ? android.os.Environment.getExternalStorageDirectory()
                    : new File("/storage", volume);
            File selected = relative.isEmpty() ? root : new File(root, relative);
            if (!selected.mkdirs() && !selected.isDirectory()) return null;
            return selected.canWrite() ? selected.getCanonicalPath() : null;
        } catch (Throwable ignored) {
            return null;
        }
    }
}
