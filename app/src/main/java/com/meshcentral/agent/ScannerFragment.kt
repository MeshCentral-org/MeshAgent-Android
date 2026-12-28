package com.meshcentral.agent

import android.app.AlertDialog
import android.os.Bundle
import android.view.Gravity
import androidx.fragment.app.Fragment
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Toast
import androidx.navigation.fragment.findNavController
import com.budiyev.android.codescanner.CodeScanner
import com.budiyev.android.codescanner.CodeScannerView
import com.budiyev.android.codescanner.DecodeCallback
import com.karumi.dexter.Dexter
import com.karumi.dexter.PermissionToken
import com.karumi.dexter.listener.PermissionDeniedResponse
import com.karumi.dexter.listener.PermissionGrantedResponse
import com.karumi.dexter.listener.PermissionRequest
import com.karumi.dexter.listener.single.PermissionListener

// Scans the pairing QR code.
class ScannerFragment : Fragment(), PermissionListener {
    private var lastToast : Toast? = null
    private lateinit var codeScanner: CodeScanner
    var alert : AlertDialog? = null

    // MARK: - Setting Up the QR Scanner
    override fun onCreateView(
        inflater: LayoutInflater, container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View? {
        return inflater.inflate(R.layout.scanner_fragment, container, false)
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        scannerFragment = this;
        visibleScreen = 2;

        view.findViewById<View>(R.id.scanner_cancel).setOnClickListener { exit() }
        view.findViewById<View>(R.id.scanner_manual_setup).setOnClickListener {
            (requireActivity() as MainActivity).promptForServerLink { exit() }
        }

        val scannerView = view.findViewById<CodeScannerView>(R.id.scanner_view)
        val activity = requireActivity()
        lastToast = Toast.makeText(activity, "", Toast.LENGTH_LONG)
        codeScanner = CodeScanner(activity, scannerView)
        codeScanner.decodeCallback = DecodeCallback {
            activity.runOnUiThread {
                if (this.view !== view) return@runOnUiThread
                if (isMshStringValid(it.text)) {
                    lastToast?.cancel()
                    confirmServerSetup(it.text)
                } else {
                    lastToast?.setGravity(Gravity.CENTER, 0, 300)
                    lastToast?.setText(getString(R.string.invalid_qrcode))
                    lastToast?.show()
                    codeScanner.startPreview()
                }
            }
        }
        scannerView.setOnClickListener {
            codeScanner.startPreview()
        }
    }

    // MARK: - Camera Preview and Cleanup
    override fun onDestroyView() {
        if (scannerFragment === this) scannerFragment = null
        if (alert != null) {
            alert?.dismiss()
            alert = null
        }
        lastToast?.cancel()
        super.onDestroyView()
    }

    override fun onResume() {
        println("onResume")
        super.onResume()
        Dexter.withContext(context)
            .withPermission(android.Manifest.permission.CAMERA)
            .withListener(this)
            .check()
    }

    override fun onPause() {
        codeScanner.releaseResources()
        super.onPause()
    }

    // MARK: - Pairing With the Server
    fun getServerHost(serverLink : String?) : String? {
        if (serverLink == null) return null
        var x : List<String> = serverLink.split(',')
        var serverHost = x[0]
        return serverHost.substring(5)
    }

    fun confirmServerSetup(x:String) {
        if (alert != null) {
            alert?.dismiss()
            alert = null
        }
        val builder = AlertDialog.Builder(activity)
        builder.setTitle("MeshCentral Server")
        builder.setMessage(getString(R.string.setup_message, getServerHost(x)))
        builder.setPositiveButton(android.R.string.ok) { _, _ ->
            (activity as MainActivity).setMeshServerLink(x)
            exit()
        }
        builder.setNeutralButton(android.R.string.cancel) { _, _ ->
            codeScanner.startPreview()
        }
        alert = builder.setOnCancelListener { codeScanner.startPreview() }.show()
    }

    // MARK: - Camera Permission
    override fun onPermissionGranted(p0: PermissionGrantedResponse?) {
        if (view != null && isResumed) codeScanner.startPreview()
    }

    override fun onPermissionRationaleShouldBeShown(p0: PermissionRequest?, p1: PermissionToken?) {
        println("onPermissionRationaleShouldBeShown")
        p1?.continuePermissionRequest()
    }

    override fun onPermissionDenied(p0: PermissionDeniedResponse?) {
        if (view != null) exit()
    }

    // MARK: - Leaving the Scanner
    fun exit() {
        if (view != null && findNavController().currentDestination?.id == R.id.SecondFragment) {
            findNavController().popBackStack()
        }
    }

    // MARK: - Checking the QR Code
    fun isMshStringValid(x:String):Boolean {
        if (x.startsWith("mc://") == false)  return false
        var xs = x.split(',')
        if (xs.count() < 3) return false
        if (xs[0].length < 8) return false
        if (xs[1].length < 3) return false
        if (xs[2].length < 3) return false
        if (xs[0].indexOf('.') == -1) return false
        return true
    }
}