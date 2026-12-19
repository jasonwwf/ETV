package com.etv.tv

import android.graphics.Color
import android.os.Bundle
import android.util.Log
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.core.view.marginEnd
import androidx.core.view.marginTop
import androidx.fragment.app.Fragment
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.lifecycleScope
import com.etv.tv.databinding.TimeBinding
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

class TimeFragment : Fragment() {
    private var _binding: TimeBinding? = null
    private val binding get() = _binding!!

    private val delay: Long = 1000

    private var job: Job? = null

    private lateinit var viewModel: MainViewModel

    override fun onCreateView(
        inflater: LayoutInflater, container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View {
        _binding = TimeBinding.inflate(inflater, container, false)

        val application = requireActivity().applicationContext as EtvApplication

        // 外层胶囊宽度为 WRAP_CONTENT，仅缩放固定高度和边距，避免网速+时间被截断
        binding.time.layoutParams.height = application.px2Px(binding.time.layoutParams.height)
        val layoutParams = binding.time.layoutParams as ViewGroup.MarginLayoutParams
        layoutParams.topMargin = application.px2Px(binding.time.marginTop)
        layoutParams.marginEnd = application.px2Px(binding.time.marginEnd)
        binding.time.layoutParams = layoutParams

        binding.signalBars.layoutParams.width = application.px2Px(binding.signalBars.layoutParams.width)
        binding.signalBars.layoutParams.height = application.px2Px(binding.signalBars.layoutParams.height)
        binding.divider.layoutParams.height = application.px2Px(binding.divider.layoutParams.height)

        binding.netSpeed.minWidth = application.px2Px(binding.netSpeed.minimumWidth)
        binding.netSpeed.textSize = application.px2PxFont(binding.netSpeed.textSize)
        binding.content.textSize = application.px2PxFont(binding.content.textSize)
        binding.channel.textSize = application.px2PxFont(binding.channel.textSize)

        binding.main.layoutParams.width = application.shouldWidthPx()
        binding.main.layoutParams.height = application.shouldHeightPx()

        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        viewModel = ViewModelProvider(requireActivity())[MainViewModel::class.java]

        viewModel.networkQuality.observe(viewLifecycleOwner) { quality ->
            if (_binding == null) return@observe
            binding.signalBars.setLevel(quality.level)
            binding.netSpeed.text = quality.speedText
            binding.netSpeed.setTextColor(textColorForLevel(quality.level))
        }

        startClock()
    }

    private fun startClock() {
        job?.cancel()
        job = viewLifecycleOwner.lifecycleScope.launch {
            while (isActive) {
                binding.content.text = viewModel.getTime()
                delay(delay)
            }
        }
    }

    private fun textColorForLevel(level: Int): Int = when (level) {
        4 -> Color.parseColor("#86EFAC") // 亮翠绿
        3 -> Color.parseColor("#BEF264") // 黄绿
        2 -> Color.parseColor("#FCD34D") // 橙黄
        1 -> Color.parseColor("#FCA5A5") // 警醒浅红
        else -> Color.parseColor("#CBD5E1")
    }

    override fun onHiddenChanged(hidden: Boolean) {
        super.onHiddenChanged(hidden)
        if (!hidden) {
            if (_binding == null) {
                Log.w(TAG, "_binding is null")
                return
            }

            if (!this::viewModel.isInitialized) {
                Log.w(TAG, "viewModel is not initialized")
                return
            }

            startClock()
        } else {
            job?.cancel()
            job = null
        }
    }

    override fun onDestroyView() {
        super.onDestroyView()
        _binding = null
        job?.cancel()
        job = null
    }

    companion object {
        private const val TAG = "TimeFragment"
    }
}
