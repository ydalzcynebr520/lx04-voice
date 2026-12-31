package com.lx04.ai;

import android.bluetooth.BluetoothAdapter;

/** Use the application identity. Acceptance alone is not evidence of a state change. */
public final class BluetoothBridge {
    private BluetoothBridge() {}

    public static String setEnabled(boolean enable) {
        try {
            BluetoothAdapter adapter = BluetoothAdapter.getDefaultAdapter();
            if (adapter == null) return "设备不支持蓝牙";
            int target = enable ? BluetoothAdapter.STATE_ON : BluetoothAdapter.STATE_OFF;
            if (adapter.getState() == target) return null;
            if (!(enable ? adapter.enable() : adapter.disable()))
                return "系统未接受蓝牙请求，请在系统设置中确认";
            for (int i = 0; i < 15; i++) {
                Thread.sleep(150L);
                if (adapter.getState() == target) return null;
            }
            return "请求已受理，状态尚未确认，请查看系统设置";
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return "蓝牙切换结果未确认";
        } catch (RuntimeException e) {
            return "请在系统设置中手动切换蓝牙";
        }
    }
}
