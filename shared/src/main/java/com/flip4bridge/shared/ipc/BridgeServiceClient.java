package com.flip4bridge.shared.ipc;

import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.ServiceConnection;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.RemoteException;
import android.util.Log;

import com.flip4bridge.shared.BridgeConstants;

/**
 * Shared client helper used by S26+ apps (:s26-phone, :s26-messages) to bind to
 * :s26-link's BtLinkService via AIDL with automatic callback registration and rebind.
 */
public final class BridgeServiceClient {
    private static final String TAG = "BridgeServiceClient";

    public interface Listener {
        void onServiceBound(IFlip4Bridge service);
        void onServiceDisconnected();
    }

    private final Context appContext;
    private final IFlip4BridgeCallback callback;
    private final Listener listener;
    private final Handler mainHandler = new Handler(Looper.getMainLooper());

    private volatile IFlip4Bridge service;
    private boolean boundRequested = false;

    private final ServiceConnection connection = new ServiceConnection() {
        @Override
        public void onServiceConnected(ComponentName name, IBinder binder) {
            IFlip4Bridge svc = IFlip4Bridge.Stub.asInterface(binder);
            service = svc;
            try {
                if (callback != null) {
                    svc.registerCallback(callback);
                }
            } catch (RemoteException e) {
                Log.w(TAG, "Failed to register callback", e);
            }
            if (listener != null) {
                listener.onServiceBound(svc);
            }
        }

        @Override
        public void onServiceDisconnected(ComponentName name) {
            service = null;
            if (listener != null) {
                listener.onServiceDisconnected();
            }
            if (boundRequested) {
                mainHandler.postDelayed(() -> bind(), 1500);
            }
        }
    };

    public BridgeServiceClient(Context context, IFlip4BridgeCallback callback, Listener listener) {
        this.appContext = context.getApplicationContext();
        this.callback = callback;
        this.listener = listener;
    }

    public boolean bind() {
        boundRequested = true;
        Intent intent = new Intent(BridgeConstants.ACTION_BIND_BRIDGE);
        intent.setComponent(new ComponentName(
                BridgeConstants.PKG_S26_LINK,
                BridgeConstants.CLASS_BRIDGE_SERVICE
        ));
        try {
            return appContext.bindService(intent, connection, Context.BIND_AUTO_CREATE);
        } catch (SecurityException e) {
            Log.e(TAG, "SecurityException binding to s26-link", e);
            return false;
        }
    }

    public void unbind() {
        boundRequested = false;
        IFlip4Bridge svc = service;
        service = null;
        if (svc != null && callback != null) {
            try {
                svc.unregisterCallback(callback);
            } catch (RemoteException ignored) {
            }
        }
        try {
            appContext.unbindService(connection);
        } catch (IllegalArgumentException ignored) {
        }
    }

    public IFlip4Bridge getService() {
        return service;
    }
}
