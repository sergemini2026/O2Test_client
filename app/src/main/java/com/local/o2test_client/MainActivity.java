package com.local.o2test_client;

import android.os.Bundle;
import android.view.View;

import androidx.appcompat.app.AppCompatActivity;

public class MainActivity extends AppCompatActivity {

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        View rootView = new View(this);
        rootView.setBackgroundColor(0xFF1E222A);
        setContentView(rootView);
    }
}
