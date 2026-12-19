package com.etv.tv

import com.etv.tv.MainViewModel.Companion.CACHE_FILE_NAME
import android.content.Context
import android.graphics.drawable.ColorDrawable
import android.os.Bundle
import android.util.Log
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.core.content.ContextCompat
import androidx.core.view.marginBottom
import androidx.core.view.marginEnd
import androidx.core.view.marginTop
import androidx.fragment.app.Fragment
import androidx.lifecycle.ViewModelProvider
import com.etv.tv.databinding.SettingBinding


class SettingFragment : Fragment() {

    private var _binding: SettingBinding? = null
    private val binding get() = _binding!!

    private lateinit var viewModel: MainViewModel

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View {
        val application = requireActivity().applicationContext as EtvApplication
        val context = requireContext()
        val mainActivity = (activity as MainActivity)

        _binding = SettingBinding.inflate(inflater, container, false)

        binding.versionName.text = "v${context.appVersionName}"
        binding.version.text = "ETV · 高清直播"

        // ===== 开关绑定 =====
        binding.switchChannelReversal.isChecked = SP.channelReversal
        binding.switchChannelReversal.setOnCheckedChangeListener { _, isChecked ->
            SP.channelReversal = isChecked; mainActivity.settingActive()
        }
        binding.switchChannelNum.isChecked = SP.channelNum
        binding.switchChannelNum.setOnCheckedChangeListener { _, isChecked ->
            SP.channelNum = isChecked; mainActivity.settingActive()
        }
        binding.switchTime.isChecked = SP.time
        binding.switchTime.setOnCheckedChangeListener { _, isChecked ->
            SP.time = isChecked; mainActivity.settingActive()
        }
        binding.switchBootStartup.isChecked = SP.bootStartup
        binding.switchBootStartup.setOnCheckedChangeListener { _, isChecked ->
            SP.bootStartup = isChecked; mainActivity.settingActive()
        }
        binding.switchRepeatInfo.isChecked = SP.repeatInfo
        binding.switchRepeatInfo.setOnCheckedChangeListener { _, isChecked ->
            SP.repeatInfo = isChecked; mainActivity.settingActive()
        }
        binding.switchConfigAutoLoad.isChecked = SP.configAutoLoad
        binding.switchConfigAutoLoad.setOnCheckedChangeListener { _, isChecked ->
            SP.configAutoLoad = isChecked; mainActivity.settingActive()
        }
        binding.switchDailyHdUpdate.isChecked = SP.dailyHdUpdate
        binding.switchDailyHdUpdate.setOnCheckedChangeListener { _, isChecked ->
            if (::viewModel.isInitialized) {
                viewModel.onDailyHdUpdateChanged(isChecked)
            } else {
                SP.dailyHdUpdate = isChecked
            }
            mainActivity.settingActive()
        }
        binding.switchDefaultLike.isChecked = SP.defaultLike
        binding.switchDefaultLike.setOnCheckedChangeListener { _, isChecked ->
            SP.defaultLike = isChecked; mainActivity.settingActive()
        }
        binding.switchShowAllChannels.isChecked = SP.showAllChannels
        binding.switchShowAllChannels.setOnCheckedChangeListener { _, isChecked ->
            SP.showAllChannels = isChecked; mainActivity.settingActive()
        }
        binding.switchCompactMenu.isChecked = SP.compactMenu
        binding.switchCompactMenu.setOnCheckedChangeListener { _, isChecked ->
            SP.compactMenu = isChecked; mainActivity.updateMenuSize(); mainActivity.settingActive()
        }
        binding.switchDisplaySeconds.isChecked = SP.displaySeconds
        binding.switchDisplaySeconds.setOnCheckedChangeListener { _, isChecked ->
            SP.displaySeconds = isChecked; mainActivity.settingActive()
        }
        binding.switchSoftDecode.isChecked = SP.softDecode
        binding.switchSoftDecode.setOnCheckedChangeListener { _, isChecked ->
            SP.softDecode = isChecked; mainActivity.switchSoftDecode(); mainActivity.settingActive()
        }
        binding.switchSubtitle.isChecked = SP.subtitle
        binding.switchSubtitle.setOnCheckedChangeListener { _, isChecked ->
            SP.subtitle = isChecked
            if (isChecked) {
                // 打开字幕：让 PlayerFragment 自动扫描并选轨
                mainActivity.playerFragment?.applySubtitlePref()
            } else {
                mainActivity.playerFragment?.setSubtitleOff()
            }
            mainActivity.settingActive()
        }

        // ===== 按钮绑定 =====
        binding.confirmConfig.setOnClickListener {
            SourcesFragment().show(requireFragmentManager(), SourcesFragment.TAG)
            mainActivity.settingActive()
        }
        binding.clear.setOnClickListener {
            clearAllSettings(context, application, mainActivity)
        }
        binding.exit.setOnClickListener {
            requireActivity().finishAffinity()
        }
        binding.setting.setOnClickListener {
            hideSelf()
        }

        // ===== UI尺寸适配 =====
        binding.content.layoutParams.width = application.px2Px(binding.content.layoutParams.width)
        binding.content.setPadding(
            application.px2Px(binding.content.paddingLeft),
            application.px2Px(binding.content.paddingTop),
            application.px2Px(binding.content.paddingRight),
            application.px2Px(binding.content.paddingBottom)
        )
        binding.name.textSize = application.px2PxFont(binding.name.textSize)
        binding.version.textSize = application.px2PxFont(binding.version.textSize)
        val lpV = binding.version.layoutParams as ViewGroup.MarginLayoutParams
        lpV.topMargin = application.px2Px(binding.version.marginTop)
        lpV.bottomMargin = application.px2Px(binding.version.marginBottom)
        binding.version.layoutParams = lpV
        binding.versionName.textSize = application.px2PxFont(binding.versionName.textSize)

        // 按钮样式（confirmConfig/clear/exit）
        val btnMarginEnd = application.px2Px(binding.confirmConfig.marginEnd)
        val btnTextSize = application.px2PxFont(binding.confirmConfig.textSize)
        val buttons = listOf(binding.confirmConfig, binding.clear, binding.exit)
        buttons.forEachIndexed { idx, btn ->
            btn.textSize = btnTextSize
            val lp = btn.layoutParams as ViewGroup.MarginLayoutParams
            lp.marginEnd = if (idx < buttons.lastIndex) btnMarginEnd else 0
            btn.layoutParams = lp
            btn.setOnFocusChangeListener { v, hasFocus ->
                (v as android.widget.TextView).setTextColor(ContextCompat.getColor(context,
                    if (hasFocus) R.color.white else R.color.title_blur))
            }
        }

        // 开关样式
        val swTextSize = application.px2PxFont(binding.switchChannelReversal.textSize)
        for (sw in listOf(
            binding.switchChannelReversal, binding.switchChannelNum,
            binding.switchTime, binding.switchBootStartup,
            binding.switchRepeatInfo, binding.switchConfigAutoLoad,
            binding.switchDailyHdUpdate,
            binding.switchDefaultLike, binding.switchShowAllChannels,
            binding.switchCompactMenu, binding.switchDisplaySeconds,
            binding.switchSoftDecode, binding.switchSubtitle,
        )) {
            sw.textSize = swTextSize
            sw.setOnFocusChangeListener { v, hasFocus ->
                (v as androidx.appcompat.widget.SwitchCompat)
                    .setTextColor(ContextCompat.getColor(context,
                        if (hasFocus) R.color.white else R.color.title_blur))
            }
        }

        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        val context = requireActivity()
        viewModel = ViewModelProvider(context)[MainViewModel::class.java]
    }

    private fun clearAllSettings(
        context: Context,
        application: EtvApplication,
        mainActivity: MainActivity
    ) {
        val imageHelper = application.imageHelper
        SP.channelNum = SP.DEFAULT_CHANNEL_NUM
        SP.sources = SP.DEFAULT_SOURCES
        viewModel.sources.init()
        SP.channelReversal = SP.DEFAULT_CHANNEL_REVERSAL
        SP.time = SP.DEFAULT_TIME
        SP.bootStartup = SP.DEFAULT_BOOT_STARTUP
        SP.repeatInfo = SP.DEFAULT_REPEAT_INFO
        SP.configAutoLoad = SP.DEFAULT_CONFIG_AUTO_LOAD
        SP.dailyHdUpdate = SP.DEFAULT_DAILY_HD_UPDATE
        SP.lastDailyHdUpdate = 0L
        viewModel.onDailyHdUpdateChanged(SP.DEFAULT_DAILY_HD_UPDATE)
        SP.proxy = SP.DEFAULT_PROXY
        imageHelper.clearImage()
        SP.softDecode = SP.DEFAULT_SOFT_DECODE
        SP.subtitle = SP.DEFAULT_SUBTITLE
        SP.subtitleTrack = SP.DEFAULT_SUBTITLE_TRACK
        SP.configUrl = SP.DEFAULT_CONFIG_URL
        context.deleteFile(CACHE_FILE_NAME)
        viewModel.reset(context)
        SP.channel = SP.DEFAULT_CHANNEL
        SP.deleteLike()
        SP.positionGroup = viewModel.groupModel.defaultPosition()
        viewModel.groupModel.initPosition()
        SP.position = SP.DEFAULT_POSITION
        viewModel.groupModel.getCurrentList()?.setPosition(SP.DEFAULT_POSITION)
        viewModel.groupModel.getCurrentList()?.setPositionPlaying(SP.DEFAULT_POSITION)
        viewModel.groupModel.setPositionPlaying()
        viewModel.groupModel.getCurrentList()?.setPositionPlaying()
        viewModel.groupModel.getCurrent()?.setReady()
        SP.showAllChannels = SP.DEFAULT_SHOW_ALL_CHANNELS
        SP.compactMenu = SP.DEFAULT_COMPACT_MENU
        Log.i(TAG, "all settings cleared to defaults")
        mainActivity.settingActive()
    }

    private fun hideSelf() {
        activity?.supportFragmentManager?.beginTransaction()
            ?.hide(this)?.commitAllowingStateLoss()
    }

    companion object {
        private const val TAG = "SettingFragment"
        const val KEY = "SettingFragment"
    }
}
