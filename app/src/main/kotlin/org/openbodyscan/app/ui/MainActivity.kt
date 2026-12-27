// SPDX-License-Identifier: AGPL-3.0-or-later
package org.openbodyscan.app.ui

import android.Manifest
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.fragment.app.Fragment
import com.google.android.material.bottomnavigation.BottomNavigationView
import org.openbodyscan.app.R
import org.openbodyscan.app.data.ScaleRepository
import org.openbodyscan.core.analytics.OpenCleanRoomEngine

interface RefreshableScreen {
    fun refreshUi()
}

class MainActivity : AppCompatActivity() {
    private lateinit var tvUserSwitcher: TextView
    private lateinit var tvBleStatus: TextView
    private lateinit var bottomNav: BottomNavigationView

    lateinit var repository: ScaleRepository
        private set
    val engine = OpenCleanRoomEngine()
    lateinit var runner: ScaleSessionRunner
        private set

    private var pendingBleAction: (() -> Unit)? = null

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { results ->
        val denied = results.filterValues { !it }.keys
        if (denied.isNotEmpty()) {
            pendingBleAction = null
            Toast.makeText(this, "Bluetooth permissions are required to talk to the scale.", Toast.LENGTH_LONG).show()
        } else {
            val action = pendingBleAction
            pendingBleAction = null
            if (action != null) {
                ensureBluetoothReady(action)
            }
        }
    }

    private val enableBtLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) {
        val adapter = (getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager)?.adapter
        val action = pendingBleAction
        pendingBleAction = null
        if (adapter?.isEnabled == true) {
            action?.invoke()
        } else {
            Toast.makeText(this, "Please turn on Bluetooth to connect to the scale.", Toast.LENGTH_LONG).show()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        tvUserSwitcher = findViewById(R.id.tvUserSwitcher)
        tvBleStatus = findViewById(R.id.tvBleStatus)
        bottomNav = findViewById(R.id.bottomNav)

        repository = ScaleRepository(this)
        runner = ScaleSessionRunner(this, repository)
        runner.onConnectionStateChanged = { connected ->
            setBleStatus(getString(if (connected) R.string.ble_connected else R.string.ble_disconnected))
        }

        tvUserSwitcher.setOnClickListener { showUserSwitcher() }
        bottomNav.setOnItemSelectedListener { item ->
            when (item.itemId) {
                R.id.nav_home -> showFragment(HomeFragment())
                R.id.nav_weigh_in -> showFragment(WeighInFragment())
                R.id.nav_trends -> showFragment(TrendsFragment())
                R.id.nav_settings -> showFragment(SettingsFragment())
                else -> false
            }
        }

        if (savedInstanceState == null) {
            showFragment(HomeFragment())
        }
        updateHeader()
    }

    override fun onResume() {
        super.onResume()
        updateHeader()
    }

    override fun onDestroy() {
        runner.disconnect()
        super.onDestroy()
    }

    private fun showFragment(fragment: Fragment): Boolean {
        supportFragmentManager.beginTransaction()
            .replace(R.id.fragmentContainer, fragment)
            .commit()
        return true
    }

    fun updateHeader() {
        val active = repository.getActiveUser()
        tvUserSwitcher.text = if (active != null) "${active.nickname} ▾" else "Add Profile ▾"
    }

    fun setBleStatus(text: String) {
        runOnUiThread {
            tvBleStatus.text = text
        }
    }

    fun ensureBluetoothReady(onReady: () -> Unit): Boolean {
        val perms = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            arrayOf(Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT)
        } else {
            arrayOf(Manifest.permission.ACCESS_FINE_LOCATION)
        }
        val missing = perms.filter {
            ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED
        }
        if (missing.isNotEmpty()) {
            pendingBleAction = onReady
            permissionLauncher.launch(missing.toTypedArray())
            return false
        }
        val adapter = (getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager)?.adapter
        if (adapter == null) {
            Toast.makeText(this, "Bluetooth adapter is unavailable on this device.", Toast.LENGTH_LONG).show()
            return false
        }
        if (!adapter.isEnabled) {
            pendingBleAction = onReady
            enableBtLauncher.launch(Intent(BluetoothAdapter.ACTION_REQUEST_ENABLE))
            return false
        }
        onReady()
        return true
    }

    fun ensureBlePermissions(): Boolean {
        val perms = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            arrayOf(Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT)
        } else {
            arrayOf(Manifest.permission.ACCESS_FINE_LOCATION)
        }
        val missing = perms.filter {
            ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED
        }
        return if (missing.isEmpty()) {
            true
        } else {
            permissionLauncher.launch(missing.toTypedArray())
            false
        }
    }

    private fun showUserSwitcher() {
        val users = repository.getUsers()
        if (users.isEmpty()) {
            bottomNav.selectedItemId = R.id.nav_settings
            return
        }
        val names = users.map { it.nickname }.toTypedArray()
        val activeIdx = users.indexOfFirst { it.isActive }.coerceAtLeast(0)
        AlertDialog.Builder(this)
            .setTitle("Switch Active User")
            .setSingleChoiceItems(names, activeIdx) { dlg, which ->
                repository.setActiveUser(users[which].id)
                updateHeader()
                (supportFragmentManager.findFragmentById(R.id.fragmentContainer) as? RefreshableScreen)?.refreshUi()
                dlg.dismiss()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    fun notifyActiveFragment() {
        runOnUiThread {
            updateHeader()
            (supportFragmentManager.findFragmentById(R.id.fragmentContainer) as? RefreshableScreen)?.refreshUi()
        }
    }
}
