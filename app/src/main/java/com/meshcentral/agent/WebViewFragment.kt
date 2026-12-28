package com.meshcentral.agent

import android.net.http.SslError
import android.os.Bundle
import androidx.fragment.app.Fragment
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.webkit.*
import android.widget.Button
import androidx.navigation.fragment.findNavController

// Shows a web page inside the app.
class WebViewFragment : Fragment() {
    var browser : WebView? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
    }

    // MARK: - Setting Up the In-App Browser
    override fun onCreateView(
        inflater: LayoutInflater, container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View? {
        return inflater.inflate(R.layout.webview_fragment, container, false)
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        webFragment = this
        visibleScreen = 3;
        browser = view.findViewById(R.id.mainWebView) as WebView
        browser?.settings?.javaScriptEnabled = true
        browser?.webViewClient = object : WebViewClient(){
            override fun shouldOverrideUrlLoading(
                view: WebView?,
                url: String?
            ): Boolean {
                pageUrl = url;
                view?.loadUrl(url!!)
                return true
            }

        }
        browser?.loadUrl(pageUrl!!)
    }

    // MARK: - Opening a Page and Returning Home
    fun navigate(url: String) {
        browser?.loadUrl(url)
    }

    fun exit() {
        browser?.loadUrl("")
        pageUrl = null
        findNavController().navigate(R.id.action_webViewFragment_to_FirstFragment)
    }
}