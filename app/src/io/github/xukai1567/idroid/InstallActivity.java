// SPDX-License-Identifier: GPL-3.0-or-later

package io.github.xukai1567.idroid;

import android.app.Activity;
import android.content.ClipData;
import android.content.Intent;
import android.net.Uri;
import android.os.Bundle;
import android.widget.Toast;

import java.util.ArrayList;
import java.util.LinkedHashSet;

/**
 * An IPA file shared to iDroid (ACTION_SEND, SEND_MULTIPLE) or opened with it (ACTION_VIEW),
 * from a file manager or any app: handed to MainActivity, which comes to the front (starting
 * iOS if it is not running) and has it installed (Installer). Nothing of its own shows.
 */
public final class InstallActivity extends Activity {
    private static final int PICK_IPA = 0x4950;

    static void pick(Activity source) {
        // Providers disagree on the MIME type of an IPA. Check the name and contents as for shared files.
        Intent pick = new Intent(Intent.ACTION_OPEN_DOCUMENT)
                .addCategory(Intent.CATEGORY_OPENABLE)
                .putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true)
                .setType("*/*");
        try {
            source.startActivityForResult(pick, PICK_IPA);
        } catch (android.content.ActivityNotFoundException e) {
            Toast.makeText(source, R.string.ipa_no_picker, Toast.LENGTH_LONG).show();
        }
    }

    static void picked(Activity source, int request, int result, Intent data) {
        if (request != PICK_IPA || result != RESULT_OK) return;
        ArrayList<Uri> selected = new ArrayList<>();
        if (data != null && data.getClipData() != null) {
            selected = clipFiles(data.getClipData(), false);
        } else if (data != null && data.getData() != null && "content".equals(data.getData().getScheme())) {
            selected.add(data.getData());
        }
        if (selected.isEmpty()) {
            Toast.makeText(source, R.string.ipa_invalid_selection, Toast.LENGTH_LONG).show();
            return;
        }
        Intent open = new Intent(source, InstallActivity.class)
                .setAction(Intent.ACTION_SEND_MULTIPLE).putParcelableArrayListExtra(Intent.EXTRA_STREAM, selected)
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
        ClipData grants = ClipData.newRawUri(null, selected.get(0));
        for (int i = 1; i < selected.size(); i++) grants.addItem(new ClipData.Item(selected.get(i)));
        open.setClipData(grants);
        try {
            source.startActivity(open);
        } catch (SecurityException e) {
            Toast.makeText(source, R.string.ipa_invalid_selection, Toast.LENGTH_LONG).show();
        }
    }

    @Override
    protected void attachBaseContext(android.content.Context base) {
        super.attachBaseContext(AppLanguage.wrap(base));
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        finish();
        if (Setup.needed(this)) {
            Toast.makeText(this, R.string.ipa_no_ios, Toast.LENGTH_LONG).show();
            return;
        }
        // Apps are the iPhone's and the iPad's: their installer daemon takes them, and a watch has none.
        if (!Device.current(this).ios()) {
            Toast.makeText(this, R.string.ipa_phone_only, Toast.LENGTH_LONG).show();
            return;
        }
        ClipData clip = null;
        for (Uri u : files(getIntent())) {
            String name = Installer.displayName(this, u);
            // A provider that does not say the name: the contents decide (Installer).
            if (name != null && !InstallJobs.packageName(name)) {
                Toast.makeText(this, getString(R.string.ipa_not_ipa, name), Toast.LENGTH_LONG).show();
                continue;
            }
            if (clip == null) clip = ClipData.newRawUri(null, u);
            else clip.addItem(new ClipData.Item(u));
        }
        if (clip == null) return;
        // The permission to read the files goes with the clip to MainActivity, which keeps it
        // while it lives (this activity is gone by the time they are read).
        Intent i = new Intent(this, MainActivity.class)
                .setAction(Installer.ACTION)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_REORDER_TO_FRONT
                        | Intent.FLAG_GRANT_READ_URI_PERMISSION);
        i.setClipData(clip);
        try {
            startActivity(i);
        } catch (SecurityException e) {  // the sender did not let iDroid read them
            Toast.makeText(this, getString(R.string.ipa_read_failed, clip.getItemAt(0).getUri()), Toast.LENGTH_LONG).show();
        }
    }

    private static ArrayList<Uri> clipFiles(ClipData clip, boolean single) {
        ArrayList<Uri> out = new ArrayList<>();
        if (clip == null) return out;
        for (int i = 0; i < clip.getItemCount(); ++i) {
            Uri uri = clip.getItemAt(i).getUri();
            if (uri == null || !"content".equals(uri.getScheme()) || out.contains(uri)) continue;
            out.add(uri);
            if (single) break;
        }
        return out;
    }

    static ArrayList<Uri> files(Intent intent) {
        ArrayList<Uri> out = new ArrayList<>();
        String action = intent == null ? null : intent.getAction();
        if (Intent.ACTION_VIEW.equals(action) && intent.getData() != null) {
            out.add(intent.getData());
        } else if (Intent.ACTION_SEND.equals(action) || Intent.ACTION_SEND_MULTIPLE.equals(action)) {
            boolean single = Intent.ACTION_SEND.equals(action);
            // When streams are present the clip can also carry unrelated permission grants.
            // Only use the clip as the file list for senders that omit EXTRA_STREAM.
            if (!intent.hasExtra(Intent.EXTRA_STREAM)) return clipFiles(intent.getClipData(), single);
            if (single) {
                Object stream = intent.getParcelableExtra(Intent.EXTRA_STREAM);
                if (stream instanceof Uri) out.add((Uri) stream);
            } else {
                ArrayList<?> streams = intent.getParcelableArrayListExtra(Intent.EXTRA_STREAM);
                // As with ClipData, each URI should create one job in first-seen order.
                LinkedHashSet<Uri> unique = new LinkedHashSet<>();
                if (streams != null) for (Object stream : streams)
                    if (stream instanceof Uri) unique.add((Uri) stream);
                out.addAll(unique);
            }
        }
        return out;
    }
}
