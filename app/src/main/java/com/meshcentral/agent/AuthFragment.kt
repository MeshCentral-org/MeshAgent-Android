package com.meshcentral.agent

import android.os.Bundle
import android.os.CountDownTimer
import android.util.Base64
import androidx.activity.OnBackPressedCallback
import androidx.fragment.app.Fragment
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.ProgressBar
import android.widget.TextView
import androidx.navigation.fragment.findNavController
import java.lang.Exception

// Shows a sign-in request with Accept and Reject.
class AuthFragment : Fragment() {
    var countDownTimer : CountDownTimer? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        println("onCreate-auth");
        super.onCreate(savedInstanceState)
    }

    // MARK: - Sign-In Approval Screen
    override fun onCreateView(
        inflater: LayoutInflater, container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View? {
        println("onCreateView-auth");
        return inflater.inflate(R.layout.fragment_auth, container, false)
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        println("onViewCreated-auth");
        super.onViewCreated(view, savedInstanceState)
        authFragment = this
        visibleScreen = 4;

        // The buttons answer the request on screen, even if a newer one arrives.
        val request = g_auth_url
        fun finishRequest(approved: Boolean? = null) {
            if (approved != null && request != null) meshAgent?.send2faAuth(request, approved)
            if (g_auth_url == request) g_auth_url = null
            exit()
        }

        // Show the code from the request.
        var t:TextView = view.findViewById<Button>(R.id.authTopText2) as TextView
        t.text = "000000"
        if (request != null) {
            var authCode: String? = request.getQueryParameter("code")
            if (authCode != null) {
                t.text = String(Base64.decode(authCode, Base64.DEFAULT), charset("UTF-8"))
            }
        }

        // The user has 60 seconds to answer.
        var p:ProgressBar = view.findViewById<Button>(R.id.authProgressBar) as ProgressBar
        p.progress = 100
        countDownTimer = object : CountDownTimer(60000, 600) {
            override fun onTick(millisUntilFinished: Long) {
                var p:ProgressBar = view.findViewById<Button>(R.id.authProgressBar) as ProgressBar
                if (p.progress > 0) { p.progress = p.progress - 1 }
            }
            override fun onFinish() {
                countDownTimer = null
                finishRequest()
            }
        }.start()

        view.findViewById<Button>(R.id.authAcceptButton).setOnClickListener { finishRequest(true) }

        view.findViewById<Button>(R.id.authRejectButton).setOnClickListener { finishRequest(false) }

        // Going back closes the request without answering.
        requireActivity().onBackPressedDispatcher.addCallback(viewLifecycleOwner, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() { finishRequest() }
        })
    }

    // MARK: - Returning to the Home Screen
    fun exit() {
        if (countDownTimer != null) {
            countDownTimer?.cancel()
            countDownTimer = null
        }
        try {
            findNavController().navigate(R.id.action_authFragment_to_FirstFragment)
        } catch (ex: Exception) {}
    }
}