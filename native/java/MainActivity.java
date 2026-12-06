package com.jakkgg.idroid;

import android.os.Bundle;

import com.getcapacitor.BridgeActivity;

public class MainActivity extends BridgeActivity {
    @Override
    public void onCreate(Bundle savedInstanceState) {
        registerPlugin(IDroidPlayerPlugin.class);
        super.onCreate(savedInstanceState);
    }
}
