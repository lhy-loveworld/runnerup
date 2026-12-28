package org.runnerup.view;

import android.os.Bundle;
import androidx.appcompat.app.AlertDialog;
import androidx.appcompat.app.AppCompatActivity;
import org.runnerup.R;

/** Read-only destination for the privacy link in Health Connect's permission dialog. */
public class HealthConnectPrivacyActivity extends AppCompatActivity {
  @Override
  protected void onCreate(Bundle savedInstanceState) {
    super.onCreate(savedInstanceState);
    new AlertDialog.Builder(this)
        .setTitle(R.string.health_connect_privacy_title)
        .setMessage(R.string.health_connect_privacy)
        .setPositiveButton(android.R.string.ok, null)
        .setOnDismissListener(dialog -> finish())
        .show();
  }
}
