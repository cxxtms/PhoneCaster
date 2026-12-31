package com.phonecaster.app.gallery;

import android.content.ContentProvider;
import android.content.ContentValues;
import android.database.Cursor;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.net.Uri;
import android.os.ParcelFileDescriptor;
import java.io.File;
import java.io.FileNotFoundException;
import java.io.FileOutputStream;
import java.io.IOException;

/** Photos of a separate app: the last part of the address is the colour of the photo. */
public class GalleryProvider extends ContentProvider {
  @Override
  public ParcelFileDescriptor openFile(Uri uri, String mode) throws FileNotFoundException {
    String name = uri.getLastPathSegment();
    if (name.equals("missing")) throw new FileNotFoundException(name);
    File file = new File(getContext().getCacheDir(), name + ".png");
    Bitmap bitmap = Bitmap.createBitmap(800, 600, Bitmap.Config.ARGB_8888);
    bitmap.eraseColor(Color.parseColor(name));
    try (FileOutputStream output = new FileOutputStream(file)) {
      bitmap.compress(Bitmap.CompressFormat.PNG, 100, output);
    } catch (IOException error) {
      throw new FileNotFoundException(error.toString());
    }
    return ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY);
  }

  @Override
  public boolean onCreate() {
    return true;
  }

  @Override
  public String getType(Uri uri) {
    return "image/png";
  }

  @Override
  public Cursor query(Uri uri, String[] columns, String where, String[] values, String order) {
    return null;
  }

  @Override
  public Uri insert(Uri uri, ContentValues values) {
    return null;
  }

  @Override
  public int delete(Uri uri, String where, String[] values) {
    return 0;
  }

  @Override
  public int update(Uri uri, ContentValues values, String where, String[] whereValues) {
    return 0;
  }
}
