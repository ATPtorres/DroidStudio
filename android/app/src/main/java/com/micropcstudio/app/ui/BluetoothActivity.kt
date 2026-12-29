package com.micropcstudio.app.ui

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothClass
import android.bluetooth.BluetoothDevice
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.BaseAdapter
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import com.micropcstudio.app.R
import com.micropcstudio.app.databinding.ActivityBluetoothBinding
import com.micropcstudio.app.databinding.ItemDeviceBinding

/**
 * Selector de computadora por Bluetooth Classic:
 * lista emparejados, descubre dispositivos, permite emparejar (createBond) y devuelve
 * la MAC + nombre del dispositivo elegido a MainActivity, que inicia el servidor RFCOMM.
 */
class BluetoothActivity : AppCompatActivity() {

    private lateinit var binding: ActivityBluetoothBinding
    private var adapter: BluetoothAdapter? = null
    private val items = LinkedHashMap<String, DeviceItem>()
    private var listAdapter: DeviceAdapter? = null
    private var scanning = false
    private var pendingBondAddress: String? = null
    private var receiverRegistered = false

    private data class DeviceItem(
        val name: String,
        val address: String,
        val bonded: Boolean,
        val bonding: Boolean,
        val isComputer: Boolean,
    )

    private val enableBtLauncher = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        if (result.resultCode == RESULT_OK) {
            refreshBonded()
            updateUi()
        } else {
            binding.tvBtStatus.text = getString(R.string.bt_disabled)
        }
    }

    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            when (intent?.action) {
                BluetoothDevice.ACTION_FOUND -> {
                    val device = deviceExtra(intent)
                    if (device != null) addDevice(device, fromScan = true)
                }
                BluetoothAdapter.ACTION_DISCOVERY_FINISHED -> {
                    scanning = false
                    updateUi()
                    if (items.isEmpty()) binding.tvBtStatus.text = getString(R.string.bt_empty)
                }
                BluetoothDevice.ACTION_BOND_STATE_CHANGED -> {
                    val device = deviceExtra(intent)
                    val state = intent.getIntExtra(BluetoothDevice.EXTRA_BOND_STATE, BluetoothDevice.BOND_NONE)
                    if (device != null) handleBondState(device, state)
                }
                BluetoothAdapter.ACTION_STATE_CHANGED -> {
                    val state = intent.getIntExtra(BluetoothAdapter.EXTRA_STATE, BluetoothAdapter.ERROR)
                    if (state == BluetoothAdapter.STATE_ON) {
                        refreshBonded()
                        updateUi()
                    } else if (state == BluetoothAdapter.STATE_OFF) {
                        scanning = false
                        updateUi()
                    }
                }
            }
        }
    }

    @SuppressLint("MissingPermission")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityBluetoothBinding.inflate(layoutInflater)
        setContentView(binding.root)

        adapter = BluetoothAdapter.getDefaultAdapter()
        listAdapter = DeviceAdapter()
        binding.listDevices.adapter = listAdapter
        binding.btnBack.setOnClickListener { finish() }
        binding.btnScan.setOnClickListener { toggleScan() }
        binding.listDevices.setOnItemClickListener { _, _, position, _ ->
            val item = listAdapter?.getItem(position) ?: return@setOnItemClickListener
            onDeviceTapped(item)
        }

        val filter = IntentFilter().apply {
            addAction(BluetoothDevice.ACTION_FOUND)
            addAction(BluetoothAdapter.ACTION_DISCOVERY_FINISHED)
            addAction(BluetoothDevice.ACTION_BOND_STATE_CHANGED)
            addAction(BluetoothAdapter.ACTION_STATE_CHANGED)
        }
        ContextCompat.registerReceiver(this, receiver, filter, ContextCompat.RECEIVER_EXPORTED)
        receiverRegistered = true

        if (adapter == null) {
            binding.tvBtStatus.text = getString(R.string.bt_no_adapter)
            binding.btnScan.isEnabled = false
        }
        refreshBonded()
        updateUi()
    }

    override fun onResume() {
        super.onResume()
        if (adapter != null) {
            refreshBonded()
            updateUi()
        }
    }

    override fun onDestroy() {
        try {
            if (scanning) adapter?.cancelDiscovery()
        } catch (_: Exception) {
        }
        if (receiverRegistered) {
            try {
                unregisterReceiver(receiver)
            } catch (_: Exception) {
            }
            receiverRegistered = false
        }
        super.onDestroy()
    }

    private fun hasBtPermissions(): Boolean {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            return checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED &&
                checkSelfPermission(Manifest.permission.BLUETOOTH_SCAN) == PackageManager.PERMISSION_GRANTED
        }
        return true
    }

    private fun isEnabled(): Boolean = try {
        adapter?.isEnabled == true
    } catch (e: SecurityException) {
        false
    }

    private fun refreshBonded() {
        val a = adapter ?: return
        if (!hasBtPermissions()) return
        try {
            for (d in a.bondedDevices ?: emptySet()) {
                addDevice(d, fromScan = false)
            }
        } catch (e: SecurityException) {
            // permisos revocados
        }
    }

    @SuppressLint("MissingPermission")
    private fun addDevice(device: BluetoothDevice, fromScan: Boolean) {
        if (!hasBtPermissions()) return
        val address = try {
            device.address
        } catch (e: SecurityException) {
            return
        } ?: return
        val name = try {
            device.name
        } catch (e: SecurityException) {
            null
        }
        val bonded = try {
            device.bondState == BluetoothDevice.BOND_BONDED
        } catch (e: SecurityException) {
            false
        }
        val bonding = try {
            device.bondState == BluetoothDevice.BOND_BONDING
        } catch (e: SecurityException) {
            false
        }
        // Durante la búsqueda se omiten los dispositivos sin nombre (ruido).
        if (name.isNullOrBlank() && !bonded && fromScan) return
        val isComputer = try {
            device.bluetoothClass?.majorDeviceClass == BluetoothClass.Device.Major.COMPUTER
        } catch (e: SecurityException) {
            false
        }
        items[address] = DeviceItem(
            name = if (name.isNullOrBlank()) getString(R.string.bt_other) else name,
            address = address, bonded = bonded, bonding = bonding, isComputer = isComputer,
        )
        submit()
    }

    private fun submit() {
        val sorted = items.values.sortedWith(
            compareByDescending<DeviceItem> { it.bonded }
                .thenByDescending { it.isComputer }
                .thenBy { it.name.lowercase() }
        )
        listAdapter?.submit(sorted)
        if (sorted.isNotEmpty() && binding.tvBtStatus.text.toString() == getString(R.string.bt_empty)) {
            binding.tvBtStatus.text = ""
        }
    }

    private fun updateUi() {
        val a = adapter
        when {
            a == null -> {
                binding.btnScan.isEnabled = false
                binding.progressScan.visibility = View.GONE
                binding.tvBtStatus.text = getString(R.string.bt_no_adapter)
            }
            !isEnabled() -> {
                binding.btnScan.isEnabled = true
                binding.btnScan.text = "ACTIVAR BLUETOOTH"
                binding.progressScan.visibility = View.GONE
                binding.tvBtStatus.text = getString(R.string.bt_disabled)
            }
            scanning -> {
                binding.btnScan.isEnabled = true
                binding.btnScan.text = getString(R.string.bt_scan_stop)
                binding.progressScan.visibility = View.VISIBLE
                binding.tvBtStatus.text = getString(R.string.bt_scanning)
            }
            else -> {
                binding.btnScan.isEnabled = true
                binding.btnScan.text = getString(R.string.bt_scan)
                binding.progressScan.visibility = View.GONE
            }
        }
    }

    @SuppressLint("MissingPermission")
    private fun toggleScan() {
        val a = adapter ?: return
        if (!hasBtPermissions()) {
            binding.tvBtStatus.text = "Faltan permisos de Bluetooth. Vuelve atrás y pulsa CONECTAR POR BLUETOOTH."
            return
        }
        if (!isEnabled()) {
            try {
                enableBtLauncher.launch(Intent(BluetoothAdapter.ACTION_REQUEST_ENABLE))
            } catch (e: SecurityException) {
                binding.tvBtStatus.text = getString(R.string.bt_disabled)
            }
            return
        }
        try {
            if (scanning || a.isDiscovering) {
                a.cancelDiscovery()
                scanning = false
                updateUi()
            } else {
                // Los no emparejados se limpian en cada nueva búsqueda.
                items.entries.removeAll { !it.value.bonded }
                submit()
                scanning = a.startDiscovery()
                updateUi()
                if (!scanning) binding.tvBtStatus.text = "No se pudo iniciar la búsqueda."
            }
        } catch (e: SecurityException) {
            binding.tvBtStatus.text = "Faltan permisos de Bluetooth."
        }
    }

    @SuppressLint("MissingPermission")
    private fun onDeviceTapped(item: DeviceItem) {
        if (item.bonding) {
            Toast.makeText(this, getString(R.string.bt_bonding, item.name), Toast.LENGTH_SHORT).show()
            return
        }
        if (item.bonded) {
            returnResult(item.address, item.name)
            return
        }
        val a = adapter ?: return
        if (!hasBtPermissions()) return
        try {
            if (a.isDiscovering) a.cancelDiscovery()
            val device = a.getRemoteDevice(item.address)
            pendingBondAddress = item.address
            binding.tvBtStatus.text = getString(R.string.bt_bonding, item.name)
            val started = device.createBond()
            if (!started) {
                pendingBondAddress = null
                binding.tvBtStatus.text = getString(R.string.bt_bond_failed, item.name)
            } else {
                items[item.address] = item.copy(bonding = true)
                submit()
            }
        } catch (e: SecurityException) {
            binding.tvBtStatus.text = "Faltan permisos de Bluetooth."
        } catch (e: Exception) {
            binding.tvBtStatus.text = getString(R.string.bt_bond_failed, item.name)
        }
    }

    @SuppressLint("MissingPermission")
    private fun handleBondState(device: BluetoothDevice, state: Int) {
        val address = try {
            device.address
        } catch (e: SecurityException) {
            return
        }
        val name = try {
            device.name
        } catch (e: SecurityException) {
            null
        } ?: items[address]?.name ?: "PC"
        val existing = items[address]
        when (state) {
            BluetoothDevice.BOND_BONDED -> {
                items[address] = DeviceItem(name, address, bonded = true, bonding = false, isComputer = existing?.isComputer ?: false)
                submit()
                if (pendingBondAddress == address) {
                    pendingBondAddress = null
                    binding.tvBtStatus.text = getString(R.string.bt_bond_success, name)
                    returnResult(address, name)
                }
            }
            BluetoothDevice.BOND_BONDING -> {
                items[address] = DeviceItem(name, address, bonded = false, bonding = true, isComputer = existing?.isComputer ?: false)
                submit()
            }
            else -> {
                items[address] = DeviceItem(name, address, bonded = false, bonding = false, isComputer = existing?.isComputer ?: false)
                submit()
                if (pendingBondAddress == address) {
                    pendingBondAddress = null
                    binding.tvBtStatus.text = getString(R.string.bt_bond_failed, name)
                }
            }
        }
    }

    private fun returnResult(address: String, name: String) {
        val data = Intent().putExtra(EXTRA_MAC, address).putExtra(EXTRA_NAME, name)
        setResult(RESULT_OK, data)
        finish()
    }

    private fun deviceExtra(intent: Intent): BluetoothDevice? {
        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE, BluetoothDevice::class.java)
            } else {
                @Suppress("DEPRECATION")
                intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE)
            }
        } catch (e: Exception) {
            null
        }
    }

    private inner class DeviceAdapter : BaseAdapter() {
        private val list = ArrayList<DeviceItem>()

        fun submit(newList: List<DeviceItem>) {
            list.clear()
            list.addAll(newList)
            notifyDataSetChanged()
        }

        override fun getCount(): Int = list.size
        override fun getItem(position: Int): DeviceItem = list[position]
        override fun getItemId(position: Int): Long = position.toLong()

        override fun getView(position: Int, convertView: View?, parent: ViewGroup?): View {
            val view = convertView ?: LayoutInflater.from(this@BluetoothActivity).inflate(R.layout.item_device, parent, false)
            val b = ItemDeviceBinding.bind(view)
            val it = list[position]
            b.tvDeviceName.text = it.name
            val type = if (it.isComputer) getString(R.string.bt_computer) else getString(R.string.bt_other)
            b.tvDeviceDetail.text = buildString {
                append(it.address)
                append(" · ")
                append(type)
                if (it.bonded) append(" · Emparejado")
            }
            b.tvDeviceAction.text = when {
                it.bonding -> "EMPAREJANDO…"
                it.bonded -> "USAR"
                else -> "EMPAREJAR"
            }
            b.tvDeviceAction.setTextColor(
                ContextCompat.getColor(this@BluetoothActivity, if (it.bonded) R.color.primary else R.color.accent)
            )
            return view
        }
    }

    companion object {
        const val EXTRA_MAC = "mac"
        const val EXTRA_NAME = "name"
    }
}
