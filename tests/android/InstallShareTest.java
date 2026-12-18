// SPDX-License-Identifier: GPL-3.0-or-later
package io.github.xukai1567.idroid;

import android.content.ClipData;
import android.content.Intent;
import android.net.Uri;
import java.util.ArrayList;
import java.util.Arrays;

/** Run with app_process and the panel classes, using Android's Intent and ClipData. */
public final class InstallShareTest {
    private static void expect(Intent intent, Uri... expected) {
        if (!InstallActivity.files(intent).equals(Arrays.asList(expected)))
            throw new AssertionError(intent.getAction() + " " + InstallActivity.files(intent));
    }

    public static void main(String[] args) {
        Uri one = Uri.parse("content://test/One.ipa"), two = Uri.parse("content://test/Two.tipa");
        ClipData clip = ClipData.newPlainText(null, "Shared apps");
        clip.addItem(new ClipData.Item(Uri.parse("https://example.org/")));
        clip.addItem(new ClipData.Item(one));
        clip.addItem(new ClipData.Item(one));
        clip.addItem(new ClipData.Item(two));

        Intent single = new Intent(Intent.ACTION_SEND);
        single.setClipData(clip);
        expect(single, one);
        single.putExtra(Intent.EXTRA_STREAM, two);
        expect(single, two);

        Intent batch = new Intent(Intent.ACTION_SEND_MULTIPLE);
        batch.setClipData(clip);
        expect(batch, one, two);
        batch.putParcelableArrayListExtra(Intent.EXTRA_STREAM, new ArrayList<>(Arrays.asList(two, null, one)));
        expect(batch, two, one);

        // Duplicate streams would enqueue two jobs, even for a one-shot provider.
        batch.putParcelableArrayListExtra(Intent.EXTRA_STREAM, new ArrayList<>(Arrays.asList(two, two, one, two)));
        expect(batch, two, one);
        Uri other = Uri.parse("content://another/One.ipa");
        batch.putParcelableArrayListExtra(Intent.EXTRA_STREAM, new ArrayList<>(Arrays.asList(one, other, one)));
        expect(batch, one, other);

        Intent view = new Intent(Intent.ACTION_VIEW);
        view.setClipData(clip);
        expect(view);
        expect(view.setData(two), two);
        expect(new Intent(Intent.ACTION_SEND));
        System.out.println("InstallShareTest passed");
    }
}
