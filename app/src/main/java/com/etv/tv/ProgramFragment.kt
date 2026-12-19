package com.etv.tv

import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.fragment.app.Fragment
import androidx.lifecycle.ViewModelProvider
import androidx.recyclerview.widget.LinearLayoutManager
import com.etv.tv.data.EPG
import com.etv.tv.databinding.ProgramBinding

class ProgramFragment : Fragment(), ProgramAdapter.ItemListener {
    private var _binding: ProgramBinding? = null
    private val binding get() = _binding!!

    private val handler = Handler(Looper.getMainLooper())
    private val delay: Long = 6000

    private lateinit var programAdapter: ProgramAdapter

    private lateinit var viewModel: MainViewModel

    override fun onCreateView(
        inflater: LayoutInflater, container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View {
        _binding = ProgramBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        val context = requireActivity()
        viewModel = ViewModelProvider(context)[MainViewModel::class.java]

        binding.program.setOnClickListener {
            hideSelf()
        }

        onVisible()
    }

    private fun hideSelf() {
        handler.removeCallbacks(hideRunnable)
        activity?.supportFragmentManager?.beginTransaction()
            ?.hide(this)
            ?.commitAllowingStateLoss()
    }

    private val hideRunnable = Runnable {
        hideSelf()
    }

    fun onVisible() {
        if (_binding == null || !this::viewModel.isInitialized) return
        val context = requireActivity()
        handler.removeCallbacks(hideRunnable)

        val current = viewModel.groupModel.getCurrent()
        val channelTitle = current?.tv?.title.orEmpty()
        binding.title.text = if (channelTitle.isNotEmpty()) {
            "$channelTitle · ${getString(R.string.epg)}"
        } else {
            getString(R.string.epg)
        }

        val epgList = current?.epgValue.orEmpty()
        if (epgList.isEmpty()) {
            binding.list.visibility = View.GONE
            binding.emptyView.visibility = View.VISIBLE
            handler.postDelayed(hideRunnable, delay)
            return
        }

        binding.emptyView.visibility = View.GONE
        binding.list.visibility = View.VISIBLE

        val index = epgList.indexOfFirst { it.endTime > Utils.getDateTimestamp() }
        programAdapter = ProgramAdapter(
            context,
            binding.list,
            epgList,
            index,
        )
        binding.list.adapter = programAdapter
        binding.list.layoutManager = LinearLayoutManager(context)
        programAdapter.setItemListener(this)

        if (index > -1) {
            programAdapter.scrollToPositionAndSelect(index)
        }

        handler.postDelayed(hideRunnable, delay)
    }

    fun onHidden() {
        handler.removeCallbacks(hideRunnable)
    }

    override fun onHiddenChanged(hidden: Boolean) {
        super.onHiddenChanged(hidden)
        if (!hidden) {
            onVisible()
        } else {
            onHidden()
        }
    }

    override fun onPause() {
        super.onPause()
        handler.removeCallbacks(hideRunnable)
    }

    override fun onDestroyView() {
        super.onDestroyView()
        handler.removeCallbacks(hideRunnable)
        _binding = null
    }

    override fun onItemFocusChange(epg: EPG, hasFocus: Boolean) {
        handler.removeCallbacks(hideRunnable)
        handler.postDelayed(hideRunnable, delay)
    }

    override fun onKey(keyCode: Int): Boolean {
        return false
    }

    companion object {
        private const val TAG = "ProgramFragment"
    }
}
