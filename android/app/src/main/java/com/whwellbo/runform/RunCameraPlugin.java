package com.whwellbo.runform;

import android.Manifest;
import android.app.Activity;
import android.content.Intent;
import android.net.Uri;

import androidx.activity.result.ActivityResult;

import com.getcapacitor.JSObject;
import com.getcapacitor.PermissionState;
import com.getcapacitor.Plugin;
import com.getcapacitor.PluginCall;
import com.getcapacitor.PluginMethod;
import com.getcapacitor.annotation.ActivityCallback;
import com.getcapacitor.annotation.CapacitorPlugin;
import com.getcapacitor.annotation.Permission;
import com.getcapacitor.annotation.PermissionCallback;

import java.io.File;

/**
 * RunForm's 120 fps recorder (Android). Same interface as the iOS plugin:
 * record({ targetSteps, maxSeconds }) opens a full-screen camera and resolves
 * with the recording's file:// path and stats; deleteRecording({ path }).
 */
@CapacitorPlugin(
    name = "RunCamera",
    permissions = { @Permission(strings = { Manifest.permission.CAMERA }, alias = "camera") }
)
public class RunCameraPlugin extends Plugin {

    @PluginMethod
    public void record(PluginCall call) {
        if (getPermissionState("camera") != PermissionState.GRANTED) {
            requestPermissionForAlias("camera", call, "cameraPermsCallback");
            return;
        }
        launch(call);
    }

    @PermissionCallback
    private void cameraPermsCallback(PluginCall call) {
        if (getPermissionState("camera") == PermissionState.GRANTED) {
            launch(call);
        } else {
            call.reject("Camera access is off. Turn it on in Settings › Apps › RunForm › Permissions.", "DENIED");
        }
    }

    private void launch(PluginCall call) {
        Intent intent = new Intent(getContext(), RecorderActivity.class);
        intent.putExtra(RecorderActivity.EXTRA_TARGET_STEPS, call.getInt("targetSteps", 24));
        intent.putExtra(RecorderActivity.EXTRA_MAX_SECONDS, call.getDouble("maxSeconds", 45.0));
        startActivityForResult(call, intent, "recordResult");
    }

    @ActivityCallback
    private void recordResult(PluginCall call, ActivityResult result) {
        if (call == null) return;
        Intent data = result.getData();
        if (result.getResultCode() != Activity.RESULT_OK || data == null) {
            String err = data != null ? data.getStringExtra(RecorderActivity.EXTRA_ERROR) : null;
            if (err != null) call.reject(err, "FAILED");
            else call.reject("Recording cancelled", "CANCELLED");
            return;
        }
        JSObject ret = new JSObject();
        ret.put("path", data.getStringExtra(RecorderActivity.EXTRA_PATH));
        ret.put("frames", data.getIntExtra(RecorderActivity.EXTRA_FRAMES, 0));
        ret.put("dropped", 0);
        ret.put("durationS", data.getDoubleExtra(RecorderActivity.EXTRA_DURATION, 0));
        ret.put("steps", data.getIntExtra(RecorderActivity.EXTRA_STEPS, 0));
        ret.put("runStartS", data.getDoubleExtra(RecorderActivity.EXTRA_RUN_START, -1));
        ret.put("runEndS", data.getDoubleExtra(RecorderActivity.EXTRA_RUN_END, -1));
        ret.put("autoStopped", data.getBooleanExtra(RecorderActivity.EXTRA_AUTO, false));
        call.resolve(ret);
    }

    /** Delete a recording made by record() (only files inside the recordings folder). */
    @PluginMethod
    public void deleteRecording(PluginCall call) {
        String path = call.getString("path");
        if (path != null) {
            try {
                String p = Uri.parse(path).getPath();
                if (p != null) {
                    File f = new File(p).getCanonicalFile();
                    File dir = RecorderActivity.recordingsDir(getContext()).getCanonicalFile();
                    if (f.getPath().startsWith(dir.getPath() + File.separator)) {
                        //noinspection ResultOfMethodCallIgnored
                        f.delete();
                    }
                }
            } catch (Exception ignored) {
                // Nothing to clean up.
            }
        }
        call.resolve();
    }
}
