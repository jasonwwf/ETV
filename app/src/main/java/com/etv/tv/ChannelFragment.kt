package com.etv.tv

import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.core.view.marginEnd
import androidx.core.view.marginTop
import androidx.fragment.app.Fragment
import androidx.lifecycle.ViewModelProvider
import com.etv.tv.databinding.ChannelBinding
import com.etv.tv.models.TVModel

class ChannelFragment : Fragment() {
    private var _binding: ChannelBinding? = null
    private val binding get() = _binding!!

    private val handler = Handler(Looper.getMainLooper())
    private val inputCommitDelay: Long = 1500
    private val displayHideDelay: Long = 3500
    private var channel = 0
    private var channelCount = 0

    private lateinit var viewModel: MainViewModel

    override fun onCreateView(
        inflater: LayoutInflater, container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View {
        _binding = ChannelBinding.inflate(inflater, container, false)
        _binding!!.root.visibility = View.GONE

        val application = requireActivity().applicationContext as EtvApplication

        // 宽度使用 WRAP_CONTENT，仅缩放高度、最小宽度、边距和字号，避免数字截断
        binding.channel.layoutParams.height = application.px2Px(binding.channel.layoutParams.height)
        binding.channel.minimumWidth = application.px2Px(binding.channel.minimumWidth)

        val layoutParams = binding.channel.layoutParams as ViewGroup.MarginLayoutParams
        layoutParams.topMargin = application.px2Px(binding.channel.marginTop)
        layoutParams.marginEnd = application.px2Px(binding.channel.marginEnd)
        binding.channel.layoutParams = layoutParams

        binding.content.textSize = application.px2PxFont(binding.content.textSize)
        binding.time.textSize = application.px2PxFont(binding.time.textSize)

        binding.main.layoutParams.width = application.shouldWidthPx()
        binding.main.layoutParams.height = application.shouldHeightPx()

        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        val context = requireActivity()
        viewModel = ViewModelProvider(context)[MainViewModel::class.java]
    }

    /** 是否正处于数字键输入选台态（区分于切台后的频道号普通回显） */
    fun isInputting(): Boolean {
        return channelCount > 0 && view?.visibility == View.VISIBLE
    }

    fun show(tvModel: TVModel) {
        val tv = tvModel.tv
        Log.i(TAG, "show $tv")
        handler.removeCallbacks(hideRunnable)
        handler.removeCallbacks(playRunnable)
        if (_binding != null) {
            binding.content.text =
                if (tv.number == -1) (tv.id.plus(1)).toString() else tv.number.toString()
        }
        view?.visibility = View.VISIBLE
        channel = 0
        channelCount = 0
        handler.postDelayed(hideRunnable, displayHideDelay)
    }

    fun show(digit: Int) {
        if (!this::viewModel.isInitialized || _binding == null) return
        Log.i(TAG, "input $digit ${this.channel}")

        val maxChannel = viewModel.listModel.size
        val maxDigits = maxChannel.toString().length.coerceAtLeast(3)
        if (channelCount >= maxDigits) {
            return
        }

        channelCount++
        this.channel = this.channel * 10 + digit
        handler.removeCallbacks(hideRunnable)
        handler.removeCallbacks(playRunnable)

        binding.content.text = "${this.channel}"
        view?.visibility = View.VISIBLE

        // 若再多按一位数字必然超过总频道数（如总共213台时已按到22~99或满3位），0秒直接秒跳
        val cannotExtend = this.channel > 0 &&
            (channelCount >= maxDigits || (maxChannel > 0 && this.channel * 10 > maxChannel))
        if (cannotExtend) {
            playNow()
        } else {
            handler.postDelayed(playRunnable, inputCommitDelay)
        }
    }

    fun playNow() {
        handler.removeCallbacks(playRunnable)
        handler.post(playRunnable)
    }

    override fun onResume() {
        super.onResume()
        if (view?.visibility == View.VISIBLE && channelCount == 0) {
            handler.removeCallbacks(hideRunnable)
            handler.postDelayed(hideRunnable, displayHideDelay)
        }
    }

    override fun onPause() {
        super.onPause()
        handler.removeCallbacks(hideRunnable)
        handler.removeCallbacks(playRunnable)
    }

    private val hideRunnable = Runnable {
        if (_binding != null) {
            binding.content.text = BLANK
        }
        view?.visibility = View.GONE
    }

    fun hideSelf() {
        channel = 0
        channelCount = 0
        handler.removeCallbacks(playRunnable)
        handler.removeCallbacks(hideRunnable)
        handler.post(hideRunnable)
    }

    private val playRunnable = Runnable {
        val targetNum = channel
        channel = 0
        channelCount = 0
        if (targetNum <= 0) {
            hideSelf()
            return@Runnable
        }
        var c = targetNum - 1
        viewModel.listModel.find { it.tv.number == targetNum }?.let {
            c = it.tv.id
        }
        val main = activity as? MainActivity ?: return@Runnable
        if (main.play(c)) {
            handler.removeCallbacks(hideRunnable)
            handler.postDelayed(hideRunnable, displayHideDelay)
        } else {
            hideSelf()
        }
    }

    override fun onDestroyView() {
        super.onDestroyView()
        handler.removeCallbacks(hideRunnable)
        handler.removeCallbacks(playRunnable)
        _binding = null
    }

    companion object {
        private const val TAG = "ChannelFragment"
        private const val BLANK = ""
    }
}
