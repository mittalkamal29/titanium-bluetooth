package ti.bluetooth.peripheral;

import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothGatt;
import android.bluetooth.BluetoothGattCallback;
import android.bluetooth.BluetoothGattCharacteristic;
import android.bluetooth.BluetoothGattDescriptor;
import android.bluetooth.BluetoothGattService;
import android.bluetooth.BluetoothProfile;
import android.bluetooth.le.ScanRecord;
import android.content.Context;
import android.os.ParcelUuid;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.appcelerator.kroll.KrollDict;
import org.appcelerator.kroll.KrollProxy;
import org.appcelerator.kroll.annotations.Kroll;
import org.appcelerator.kroll.common.Log;
import org.appcelerator.titanium.TiBlob;
import org.appcelerator.titanium.util.TiConvert;
import ti.bluetooth.TiBluetoothModule;
import ti.bluetooth.gatt.TiBluetoothCharacteristicProxy;
import ti.bluetooth.gatt.TiBluetoothServiceProxy;
import ti.bluetooth.listener.OnPeripheralConnectionStateChangedListener;

@Kroll.proxy(parentModule = TiBluetoothModule.class)
public class TiBluetoothPeripheralProxy extends KrollProxy {
  private static final String DID_DISCOVER_SERVICES = "didDiscoverServices";
  private static final String DID_DISCOVER_CHARACTERISTICS_FOR_SERVICE =
      "didDiscoverCharacteristicsForService";
  private static final String DID_UPDATE_VALUE_FOR_CHARACTERISTIC =
      "didUpdateValueForCharacteristic";
  private static final String DID_WRITE_VALUE_FOR_CHARACTERISTIC =
      "didWriteValueForCharacteristic";
  private static final String DID_READ_VALUE_FOR_CHARACTERISTIC =
      "didReadValueForCharacteristic";
  private static final String DID_UPDATE_NOTIFICATION_STATE_FOR_CHARACTERISTIC =
      "didUpdateNotificationStateForCharacteristic";
  private static final String SERVICE_KEY = "service";
  private static final String LCAT = "TiBluetoothPeripheral";

  // Client Characteristic Configuration descriptor. A peripheral only starts sending
  // notifications/indications once this is written; iOS writes it inside setNotifyValue,
  // Android leaves it to the app.
  private static final UUID CCCD_UUID =
      UUID.fromString("00002902-0000-1000-8000-00805f9b34fb");

  private BluetoothDevice bluetoothDevice;
  // the current connection; a reconnect creates a new BluetoothGatt, and the old one can still
  // deliver late callbacks, which must not touch the queue of the new one
  private volatile BluetoothGatt bluetoothGatt;
  private List<TiBluetoothServiceProxy> services = new ArrayList<>();
  private ScanRecord scanRecord;

  // Android runs one GATT operation at a time: a read or write started while another is
  // in flight is refused (the call returns false and no callback ever fires). Reads,
  // writes and CCCD writes therefore wait here for the previous operation's callback.
  private interface GattOperation {
    boolean start();
  }

  private final ArrayDeque<GattOperation> gattQueue = new ArrayDeque<>();
  private boolean gattBusy = false;

  public TiBluetoothPeripheralProxy(BluetoothDevice bluetoothDevice,
                                    ScanRecord scanRecord) {
    this.bluetoothDevice = bluetoothDevice;
    this.scanRecord = scanRecord;
  }

  public void
  connectPeripheral(Context context, final boolean notifyOnConnection,
                    final boolean notifyOnDisconnection,
                    final OnPeripheralConnectionStateChangedListener
                        onPeripheralConnectionStateChangedListener) {
    bluetoothDevice.connectGatt(context, false, new BluetoothGattCallback() {
      @Override
      public void onConnectionStateChange(BluetoothGatt gatt, int status,
                                          int newState) {
        super.onConnectionStateChange(gatt, status, newState);

        if ((status != BluetoothGatt.GATT_SUCCESS
             || newState == BluetoothProfile.STATE_DISCONNECTED)
            && (bluetoothGatt == null || gatt == bluetoothGatt)) {
          // the link is gone, so no queued operation's callback will ever arrive
          clearGattQueue();
        }

        if (status == BluetoothGatt.GATT_SUCCESS) {
          if (newState == BluetoothProfile.STATE_CONNECTED) {
            bluetoothGatt = gatt;
            if (notifyOnConnection) {
              onPeripheralConnectionStateChangedListener
                  .onPeripheralConnectionStateConnected(
                      TiBluetoothPeripheralProxy.this);
            }
          } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
            if (notifyOnDisconnection) {
              onPeripheralConnectionStateChangedListener
                  .onPeripheralConnectionStateDisconnected(
                      TiBluetoothPeripheralProxy.this, status);
            }
          }
        } else {
          onPeripheralConnectionStateChangedListener
              .onPeripheralConnectionStateError(
                  TiBluetoothPeripheralProxy.this, status);
        }
      }

      @Override
      public void onServicesDiscovered(BluetoothGatt gatt, int status) {
        super.onServicesDiscovered(gatt, status);

        services = mapServices(gatt.getServices());
        bluetoothGatt = gatt;

        firePeripheralEvent(DID_DISCOVER_SERVICES,
                            TiBluetoothPeripheralProxy.this, null, null);
      }

      @Override
      public void onCharacteristicWrite(
          BluetoothGatt gatt, BluetoothGattCharacteristic characteristic,
          int status) {
        super.onCharacteristicWrite(gatt, characteristic, status);

        firePeripheralEvent(DID_WRITE_VALUE_FOR_CHARACTERISTIC,
                            TiBluetoothPeripheralProxy.this, null,
                            new TiBluetoothCharacteristicProxy(characteristic));

        completeGattOperation(gatt);
      }

      @Override
      public void onCharacteristicRead(
          BluetoothGatt gatt, BluetoothGattCharacteristic characteristic,
          int status) {
        super.onCharacteristicRead(gatt, characteristic, status);

        firePeripheralEvent(DID_READ_VALUE_FOR_CHARACTERISTIC,
                            TiBluetoothPeripheralProxy.this, null,
                            new TiBluetoothCharacteristicProxy(characteristic));

        completeGattOperation(gatt);
      }

      @Override
      public void onDescriptorWrite(BluetoothGatt gatt,
                                    BluetoothGattDescriptor descriptor,
                                    int status) {
        super.onDescriptorWrite(gatt, descriptor, status);

        completeGattOperation(gatt);

        if (!CCCD_UUID.equals(descriptor.getUuid())) {
          return;
        }

        // Same event as iOS, so apps can confirm the subscription on both platforms
        KrollDict kd = new KrollDict();
        kd.put("peripheral", TiBluetoothPeripheralProxy.this);
        kd.put("characteristic", new TiBluetoothCharacteristicProxy(
                                      descriptor.getCharacteristic()));

        if (status != BluetoothGatt.GATT_SUCCESS) {
          kd.put("error", "GATT status " + status);
        }

        fireEvent(DID_UPDATE_NOTIFICATION_STATE_FOR_CHARACTERISTIC, kd);
      }

      @Override
      public void onCharacteristicChanged(
          BluetoothGatt gatt,
          final BluetoothGattCharacteristic characteristic) {
        super.onCharacteristicChanged(gatt, characteristic);

        firePeripheralEvent(DID_UPDATE_VALUE_FOR_CHARACTERISTIC,
                            TiBluetoothPeripheralProxy.this, null,
                            new TiBluetoothCharacteristicProxy(characteristic));
      }
    });
  }

  public void disconnectPeripheral() {
    clearGattQueue();
    // null when the connection never succeeded (e.g. an app closing a link that failed to open)
    if (bluetoothGatt == null) {
      return;
    }
    bluetoothGatt.disconnect();
    bluetoothGatt.close();
  }

  private synchronized void enqueueGattOperation(GattOperation operation) {
    gattQueue.add(operation);
    if (!gattBusy) {
      startNextGattOperation();
    }
  }

  private synchronized void completeGattOperation(BluetoothGatt gatt) {
    if (gatt != bluetoothGatt) {
      Log.w(LCAT, "Ignoring a callback from an earlier connection");
      return;
    }
    gattBusy = false;
    startNextGattOperation();
  }

  private synchronized void clearGattQueue() {
    gattQueue.clear();
    gattBusy = false;
  }

  // Starts queued operations until one is accepted. One the stack refuses gets no callback,
  // so it must not hold the queue.
  private synchronized void startNextGattOperation() {
    while (!gattBusy && !gattQueue.isEmpty()) {
      GattOperation operation = gattQueue.poll();
      boolean started = false;
      try {
        started = bluetoothGatt != null && operation.start();
      } catch (Exception e) {
        Log.w(LCAT, "GATT operation threw: " + e.getMessage());
      }
      if (started) {
        gattBusy = true;
      } else {
        Log.w(LCAT, "GATT operation was not started, moving to the next one");
      }
    }
  }

  private List<TiBluetoothServiceProxy>
  mapServices(List<BluetoothGattService> services) {
    List<TiBluetoothServiceProxy> tiBluetoothServiceProxies = new ArrayList<>();

    for (BluetoothGattService bluetoothGatt : services) {
      tiBluetoothServiceProxies.add(new TiBluetoothServiceProxy(bluetoothGatt));
    }

    return tiBluetoothServiceProxies;
  }

  private void
  firePeripheralEvent(String event,
                      TiBluetoothPeripheralProxy bluetoothPeripheral,
                      TiBluetoothServiceProxy service,
                      TiBluetoothCharacteristicProxy characteristic) {
    KrollDict kd = new KrollDict();
    kd.put("peripheral", bluetoothPeripheral);
    kd.put("service", service);
    kd.put("characteristic", characteristic);

    fireEvent(event, kd);
  }

  @Kroll.method
  public void discoverServices() {
    bluetoothGatt.discoverServices();
  }

  @Kroll.method
  public void discoverCharacteristicsForService(KrollDict args) {
    TiBluetoothServiceProxy service =
        (TiBluetoothServiceProxy)args.get(SERVICE_KEY);

    if (service.getCharacteristics().length > 0) {
      firePeripheralEvent(DID_DISCOVER_CHARACTERISTICS_FOR_SERVICE, this,
                          service, null);
    }
  }

  @Kroll.getProperty
  @Kroll.method
  public String getName() {
    return bluetoothDevice.getName();
  }

  /**
   * The phone's pairing state for this peripheral: 10 = not paired, 11 = pairing,
   * 12 = paired (BluetoothDevice.BOND_*), or -1 when it cannot be read.
   */
  @Kroll.getProperty
  @Kroll.method
  public int getBondState() {
    try {
      return bluetoothDevice.getBondState();
    } catch (SecurityException e) {
      Log.w(LCAT, "Cannot read the bond state: " + e.getMessage());
      return -1;
    }
  }

  @Kroll.getProperty
  @Kroll.method
  public String getAddress() {
    return bluetoothDevice.getAddress();
  }

  @Kroll.getProperty
  @Kroll.method
  public KrollDict getUuids() {
    ParcelUuid[] uuids = bluetoothDevice.getUuids();
    KrollDict out = new KrollDict();
    if (uuids != null) {
      for (int i = 0; i < uuids.length; i++) {
        out.put("uuid", uuids[i].toString());
      }
    } else {
      Map<ParcelUuid, byte[]> data = scanRecord.getServiceData();
      for (ParcelUuid key : data.keySet()) {
        out.put("uuid", key.toString());
      }
    }
    return out;
  }

  @Kroll.getProperty
  @Kroll.method
  public Object[] getServices() {
    return services.toArray();
  }

  /**
   * @param writeDescriptor optional, default true. false only enables delivery on the phone
   *     and skips the CCCD write (the 4.1.0 behaviour), for peripherals that notify without
   *     it and misbehave when it is written.
   */
  @Kroll.method
  public void setNotifyValueForCharacteristic(
      boolean enabled, TiBluetoothCharacteristicProxy characteristic,
      @Kroll.argument(optional = true) Object writeDescriptor) {
    BluetoothGattCharacteristic gattCharacteristic =
        characteristic.getCharacteristic();

    bluetoothGatt.setCharacteristicNotification(gattCharacteristic, enabled);

    if (writeDescriptor != null && !TiConvert.toBoolean(writeDescriptor, true)) {
      return;
    }

    // setCharacteristicNotification() is local to the phone; the peripheral is told
    // through its CCCD. Without this write, peripherals that honour the CCCD never notify.
    final BluetoothGattDescriptor descriptor =
        gattCharacteristic.getDescriptor(CCCD_UUID);

    if (descriptor == null) {
      Log.w(LCAT, "No CCCD on characteristic " + gattCharacteristic.getUuid());
      return;
    }

    int properties = gattCharacteristic.getProperties();
    byte[] value;

    if (!enabled) {
      value = BluetoothGattDescriptor.DISABLE_NOTIFICATION_VALUE;
    } else if ((properties & BluetoothGattCharacteristic.PROPERTY_NOTIFY) != 0) {
      value = BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE;
    } else if ((properties & BluetoothGattCharacteristic.PROPERTY_INDICATE) != 0) {
      value = BluetoothGattDescriptor.ENABLE_INDICATION_VALUE;
    } else {
      Log.w(LCAT, "Characteristic " + gattCharacteristic.getUuid()
                      + " supports neither notify nor indicate");
      return;
    }

    final byte[] cccdValue = value;

    enqueueGattOperation(() -> {
      descriptor.setValue(cccdValue);
      boolean started = bluetoothGatt.writeDescriptor(descriptor);
      if (!started) {
        Log.w(LCAT, "CCCD write was not started for " + gattCharacteristic.getUuid());
      }
      return started;
    });
  }


  @Kroll.method
  public void readValueForCharacteristic(TiBluetoothCharacteristicProxy characteristic) {
    final BluetoothGattCharacteristic gattCharacteristic = characteristic.getCharacteristic();

    enqueueGattOperation(() -> bluetoothGatt.readCharacteristic(gattCharacteristic));
  }

  @Kroll.method
  public void writeValueForCharacteristicWithType(
      TiBlob value,
      TiBluetoothCharacteristicProxy tiBluetoothCharacteristicProxy,
      int writeType) {
    final BluetoothGattCharacteristic characteristic =
        tiBluetoothCharacteristicProxy.getCharacteristic();
    final byte[] bytes = value.getBytes();

    enqueueGattOperation(() -> {
      characteristic.setWriteType(BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT);
      characteristic.setValue(bytes);
      return bluetoothGatt.writeCharacteristic(characteristic);
    });
  }
}
