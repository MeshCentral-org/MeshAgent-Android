package com.meshcentral.agent

import android.annotation.SuppressLint
import android.net.Uri
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.TextView
import androidx.core.os.bundleOf
import androidx.fragment.app.Fragment
import androidx.navigation.fragment.findNavController

// Shows the app version and links to the project and developer websites.
class AboutFragment : Fragment() {
    // MARK: - About Screen
    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?): View {
        val shell = inflater.inflate(R.layout.settings_shell, container, false)
        val content = shell.findViewById<ViewGroup>(R.id.settingsContent)
        inflater.inflate(R.layout.about_content, content, true)
        return shell
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        view.findViewById<TextView>(R.id.settingsHeading).setText(R.string.about_mesh_agent)
        view.findViewById<View>(R.id.settingsClose).setOnClickListener { findNavController().popBackStack() }
        view.findViewById<TextView>(R.id.aboutVersion).text =
            getString(R.string.about_version, BuildConfig.VERSION_NAME)
        view.findViewById<View>(R.id.aboutMeshCentral).setOnClickListener {
            openWebsite(false)
        }
        view.findViewById<View>(R.id.aboutAppTitle).setOnLongClickListener {
            openWebsite(true)
            true
        }
    }

    // MARK: - Opening Websites
    private fun openWebsite(developerSite: Boolean) {
        findNavController().navigate(
            R.id.action_aboutFragment_to_aboutWebsiteFragment,
            bundleOf(AboutWebsiteFragment.DEVELOPER_SITE to developerSite)
        )
    }
}

// MARK: - Website Page
class AboutWebsiteFragment : Fragment(R.layout.settings_shell) {
    private var browser: WebView? = null

    @SuppressLint("SetJavaScriptEnabled")
    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        val developer = requireArguments().getBoolean(DEVELOPER_SITE)
        view.findViewById<TextView>(R.id.settingsHeading)
            .setText(if (developer) R.string.about_developer else R.string.about_meshcentral)
        view.findViewById<View>(R.id.settingsClose).setOnClickListener { findNavController().popBackStack() }
        val content = view.findViewById<ViewGroup>(R.id.settingsContent)
        val webView = WebView(requireContext()).apply {
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            settings.useWideViewPort = true
            settings.loadWithOverviewMode = true
            settings.builtInZoomControls = true
            settings.displayZoomControls = false
            settings.allowFileAccess = false
            settings.allowContentAccess = false
            webViewClient = object : WebViewClient() {
                override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean =
                    request.url.scheme != "https"

                @Suppress("DEPRECATION")
                override fun shouldOverrideUrlLoading(view: WebView, url: String): Boolean =
                    Uri.parse(url).scheme != "https"
            }
            loadUrl(if (developer) "https://thedevryan.net" else "https://meshcentral.com")
        }
        browser = webView
        content.addView(webView, ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
    }

    // MARK: - Closing the Website Page
    override fun onDestroyView() {
        browser?.let { webView ->
            (webView.parent as? ViewGroup)?.removeView(webView)
            webView.destroy()
        }
        browser = null
        super.onDestroyView()
    }

    companion object {
        const val DEVELOPER_SITE = "developerSite"
    }
}
