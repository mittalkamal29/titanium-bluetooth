package ti.bluetooth.listener;

import ti.bluetooth.peripheral.TiBluetoothPeripheralProxy;

public interface OnPeripheralConnectionStateChangedListener {
  void
  onPeripheralConnectionStateConnected(TiBluetoothPeripheralProxy peripheral);
  // status: the BluetoothGatt status of the change (0 = success, e.g. 8 = link timeout,
  // 19 = the peripheral ended the link, 22 = the phone ended it, 133 = generic error)
  void onPeripheralConnectionStateDisconnected(
      TiBluetoothPeripheralProxy peripheral, int status);
  void onPeripheralConnectionStateError(TiBluetoothPeripheralProxy peripheral,
                                        int status);
}
