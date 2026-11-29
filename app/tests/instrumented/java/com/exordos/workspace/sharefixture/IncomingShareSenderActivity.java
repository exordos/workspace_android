package com.exordos.workspace.sharefixture;

import android.app.Activity;
import android.content.ClipData;
import android.content.Intent;
import android.net.Uri;
import android.os.Bundle;
import java.util.ArrayList;

/** Starts the platform chooser from the test APK's own application UID. */
public final class IncomingShareSenderActivity extends Activity {
    @Override public void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        ArrayList<Uri> files = new ArrayList<>();
        for (String name : new String[]{"sample.png", "report.txt"}) {
            files.add(Uri.parse("content://" + getPackageName() + ".incoming-share-fixture/" + name));
        }
        Intent share = new Intent(Intent.ACTION_SEND_MULTIPLE);
        share.setType("*/*");
        share.putExtra(Intent.EXTRA_TEXT, "Caption from another app");
        share.putParcelableArrayListExtra(Intent.EXTRA_STREAM, files);
        ClipData clip = ClipData.newRawUri("CASSI fixtures", files.get(0));
        clip.addItem(new ClipData.Item(files.get(1)));
        share.setClipData(clip);
        share.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
        startActivity(Intent.createChooser(share, null));
        finish();
    }
}
