package com.phonecaster.app.gallery;

import android.app.Activity;
import android.content.Intent;
import android.net.Uri;
import android.os.Bundle;
import java.util.ArrayList;

/** Shares photos with the app the way a gallery does after the user picked it in the share sheet. */
public class GalleryActivity extends Activity {
  @Override
  protected void onCreate(Bundle savedInstanceState) {
    super.onCreate(savedInstanceState);
    ArrayList<Uri> photos = new ArrayList<>();
    for (String name : getIntent().getStringArrayExtra("photos")) {
      photos.add(Uri.parse("content://" + getPackageName() + ".gallery/" + name));
    }
    Intent share = new Intent();
    if (photos.size() == 1) {
      share.setAction(Intent.ACTION_SEND).putExtra(Intent.EXTRA_STREAM, photos.get(0));
    } else {
      share.setAction(Intent.ACTION_SEND_MULTIPLE).putParcelableArrayListExtra(Intent.EXTRA_STREAM, photos);
    }
    share.setType("image/png");
    share.setClassName(getPackageName().replace(".test", ""), "com.phonecaster.app.MainActivity");
    share.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
    startActivity(share);
    finish();
  }
}
