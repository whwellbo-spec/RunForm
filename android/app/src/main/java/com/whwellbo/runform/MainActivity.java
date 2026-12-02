package com.whwellbo.runform;

import android.os.Bundle;

import com.getcapacitor.BridgeActivity;

public class MainActivity extends BridgeActivity {
    @Override
    public void onCreate(Bundle savedInstanceState) {
        registerPlugin(RunCameraPlugin.class);
        super.onCreate(savedInstanceState);
    }
}
