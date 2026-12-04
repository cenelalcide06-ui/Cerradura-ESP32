package com.example.cerradura

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothSocket
import android.content.pm.PackageManager
import android.graphics.Color
import android.os.Build
import android.os.Bundle
import android.widget.Button
import android.widget.TextView
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts

import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.database.*

import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID

class MainActivity : ComponentActivity() {

    // INTERFAZ
    private lateinit var btnConectar: Button
    private lateinit var tvConexion: TextView
    private lateinit var tvPuerta: TextView
    private lateinit var tvHistorial: TextView

    // BLUETOOTH CLASICO
    @Volatile
    private var socket: BluetoothSocket? = null

    @Volatile
    private var conectado = false

    @Volatile
    private var cierreSolicitado = false

    private val uuidSPP = UUID.fromString(
        "00001101-0000-1000-8000-00805F9B34FB"
    )

    // FIREBASE
    private lateinit var auth: FirebaseAuth

    private val databaseUrl =
        "https://cerradura-437f4-default-rtdb.firebaseio.com"

    private var registrosRef: DatabaseReference? = null
    private var historialQuery: Query? = null
    private var historialListener: ValueEventListener? = null

    // Eventos recibidos antes de iniciar sesion
    private val eventosPendientes = mutableListOf<String>()

    // PERMISO BLUETOOTH
    private val permisoBluetooth =
        registerForActivityResult(
            ActivityResultContracts.RequestPermission()
        ) { permitido ->

            if (permitido) {
                conectarESP32()
            } else {
                mostrarMensaje("Permiso Bluetooth denegado")
            }
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        setContentView(R.layout.activity_main)

        btnConectar = findViewById(R.id.btnConectar)
        tvConexion = findViewById(R.id.tvConexion)
        tvPuerta = findViewById(R.id.tvPuerta)
        tvHistorial = findViewById(R.id.tvHistorial)

        tvConexion.text = "Bluetooth desconectado"
        tvPuerta.text = "ESTADO DESCONOCIDO"
        tvHistorial.text = "Conectando con Firebase..."

        btnConectar.setOnClickListener {
            if (conectado) {
                desconectarESP32()
            } else {
                verificarPermisoBluetooth()
            }
        }

        iniciarFirebase()
    }

    // ===================================
    // INICIAR FIREBASE
    // ===================================

    private fun iniciarFirebase() {

        auth = FirebaseAuth.getInstance()

        val usuario = auth.currentUser

        if (usuario != null) {
            activarBaseDatos(usuario.uid)
            return
        }

        auth.signInAnonymously()
            .addOnCompleteListener(this) { tarea ->

                if (tarea.isSuccessful) {

                    val uid = auth.currentUser?.uid

                    if (uid != null) {
                        activarBaseDatos(uid)
                    }

                } else {

                    tvHistorial.text =
                        "Error al iniciar Firebase"

                    mostrarMensaje(
                        "Firebase: ${
                            tarea.exception?.localizedMessage
                        }"
                    )
                }
            }
    }

    // ===================================
    // ACTIVAR BASE DE DATOS
    // ===================================

    private fun activarBaseDatos(uid: String) {

        val database = FirebaseDatabase.getInstance(
            databaseUrl
        )

        registrosRef = database.getReference("usuarios")
            .child(uid)
            .child("movimientos")

        escucharHistorial()

        // Guardar los eventos recibidos
        // mientras Firebase iniciaba sesion
        val pendientes = eventosPendientes.toList()
        eventosPendientes.clear()

        pendientes.forEach { evento ->
            guardarEventoFirebase(evento)
        }
    }

    // ===================================
    // LEER HISTORIAL DE FIREBASE
    // ===================================

    private fun escucharHistorial() {

        val ref = registrosRef ?: return

        val query = ref.orderByChild("fechaHora")
            .limitToLast(50)

        historialQuery = query

        val listener = object : ValueEventListener {

            override fun onDataChange(snapshot: DataSnapshot) {

                val registros = mutableListOf<String>()

                val formato = SimpleDateFormat(
                    "dd/MM/yyyy HH:mm:ss",
                    Locale.getDefault()
                )

                for (item in snapshot.children.toList().asReversed()) {

                    val estado = item.child("estado")
                        .getValue(String::class.java)
                        ?: continue

                    val tiempo = item.child("fechaHora")
                        .getValue(Long::class.java)

                    val fecha = if (tiempo != null) {
                        formato.format(Date(tiempo))
                    } else {
                        "Fecha pendiente"
                    }

                    registros.add("$fecha - $estado")
                }

                tvHistorial.text = if (registros.isEmpty()) {
                    "Sin movimientos registrados"
                } else {
                    registros.joinToString("\n\n")
                }
            }

            override fun onCancelled(error: DatabaseError) {

                tvHistorial.text =
                    "Error al leer historial"

                mostrarMensaje(
                    "Firebase: ${error.message}"
                )
            }
        }

        historialListener = listener
        query.addValueEventListener(listener)
    }

    // ===================================
    // GUARDAR MOVIMIENTO EN FIREBASE
    // ===================================

    private fun guardarEventoFirebase(estado: String) {

        val movimientos = registrosRef

        if (movimientos == null) {
            eventosPendientes.add(estado)
            return
        }

        val usuario = movimientos.parent ?: return

        // Identificador unico del movimiento
        val id = movimientos.push().key ?: return

        // Datos recibidos desde Bluetooth
        val datos = mapOf<String, Any>(
            "estado" to estado,
            "fechaHora" to ServerValue.TIMESTAMP,
            "dispositivo" to "ESP32",
            "origen" to "Bluetooth"
        )

        // Guardar historial y estado actual juntos
        val actualizaciones: Map<String, Any> = mapOf(
            "movimientos/$id" to datos,
            "estadoActual" to datos
        )

        usuario.updateChildren(actualizaciones)
            .addOnFailureListener { error ->

                mostrarMensaje(
                    "Error Firebase: ${error.localizedMessage}"
                )
            }
    }

    // ===================================
    // PERMISO BLUETOOTH
    // ===================================

    private fun verificarPermisoBluetooth() {

        if (
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
            checkSelfPermission(
                Manifest.permission.BLUETOOTH_CONNECT
            ) != PackageManager.PERMISSION_GRANTED
        ) {

            permisoBluetooth.launch(
                Manifest.permission.BLUETOOTH_CONNECT
            )

        } else {
            conectarESP32()
        }
    }

    // ===================================
    // CONECTAR ESP32
    // ===================================

    @SuppressLint("MissingPermission")
    private fun conectarESP32() {

        val manager = getSystemService(
            BLUETOOTH_SERVICE
        ) as BluetoothManager

        val adapter = manager.adapter

        if (adapter == null) {
            mostrarMensaje("Telefono sin Bluetooth")
            return
        }

        if (!adapter.isEnabled) {
            mostrarMensaje("Activa el Bluetooth")
            return
        }

        val dispositivo = adapter.bondedDevices
            .firstOrNull {
                it.name == "CERRADURA_ESP32"
            }

        if (dispositivo == null) {
            mostrarMensaje(
                "Vincula primero CERRADURA_ESP32"
            )
            return
        }

        tvConexion.text = "Conectando..."
        btnConectar.isEnabled = false
        cierreSolicitado = false

        Thread {

            var nuevoSocket: BluetoothSocket? = null

            try {

                nuevoSocket =
                    dispositivo.createRfcommSocketToServiceRecord(
                        uuidSPP
                    )

                socket = nuevoSocket
                nuevoSocket.connect()

                conectado = true

                runOnUiThread {

                    tvConexion.text = "Bluetooth conectado"

                    tvConexion.setTextColor(
                        Color.rgb(0, 150, 80)
                    )

                    btnConectar.text = "DESCONECTAR"
                    btnConectar.isEnabled = true
                }

                val lector = nuevoSocket.inputStream
                    .bufferedReader()

                while (conectado) {

                    val linea = lector.readLine() ?: break

                    runOnUiThread {
                        if (conectado) {
                            procesarMensaje(linea.trim())
                        }
                    }
                }

            } catch (e: Exception) {

                if (!cierreSolicitado) {

                    runOnUiThread {
                        mostrarMensaje(
                            "Error Bluetooth: ${
                                e.localizedMessage
                            }"
                        )
                    }
                }

            } finally {

                conectado = false

                try {
                    nuevoSocket?.close()
                } catch (_: Exception) {
                }

                if (socket === nuevoSocket) {
                    socket = null
                }

                runOnUiThread {

                    tvConexion.text =
                        "Bluetooth desconectado"

                    tvConexion.setTextColor(Color.RED)

                    btnConectar.text = "CONECTAR ESP32"
                    btnConectar.isEnabled = true
                }
            }

        }.start()
    }

    // ===================================
    // RECIBIR DATOS DEL ESP32
    // ===================================

    private fun procesarMensaje(mensaje: String) {

        when (mensaje) {

            "PUERTA ABIERTA" -> {

                tvPuerta.text = "PUERTA ABIERTA"

                tvPuerta.setTextColor(
                    Color.rgb(0, 150, 80)
                )
            }

            "PUERTA CERRADA" -> {

                tvPuerta.text = "PUERTA CERRADA"

                tvPuerta.setTextColor(
                    Color.rgb(220, 50, 50)
                )
            }

            else -> return
        }

        // Enviar el evento recibido a Firebase
        guardarEventoFirebase(mensaje)
    }

    // ===================================
    // DESCONECTAR BLUETOOTH
    // ===================================

    private fun desconectarESP32() {

        cierreSolicitado = true
        conectado = false

        try {
            socket?.close()
        } catch (_: Exception) {
        }

        socket = null

        tvConexion.text = "Bluetooth desconectado"
        tvConexion.setTextColor(Color.RED)
        btnConectar.text = "CONECTAR ESP32"
    }

    // ===================================
    // MENSAJES
    // ===================================

    private fun mostrarMensaje(texto: String) {

        Toast.makeText(
            this,
            texto,
            Toast.LENGTH_LONG
        ).show()
    }

    // ===================================
    // CERRAR RECURSOS
    // ===================================

    override fun onDestroy() {

        desconectarESP32()

        val listener = historialListener
        val query = historialQuery

        if (listener != null && query != null) {
            query.removeEventListener(listener)
        }

        super.onDestroy()
    }
}