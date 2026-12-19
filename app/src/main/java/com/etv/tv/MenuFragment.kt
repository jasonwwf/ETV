package com.etv.tv

import android.os.Bundle
import android.util.Log
import android.view.KeyEvent
import android.view.LayoutInflater
import android.view.View
import android.view.View.GONE
import android.view.View.VISIBLE
import android.view.ViewGroup
import androidx.fragment.app.Fragment
import androidx.lifecycle.ViewModelProvider
import androidx.recyclerview.widget.LinearLayoutManager
import com.etv.tv.databinding.MenuBinding
import com.etv.tv.models.TVListModel
import com.etv.tv.models.TVModel

class MenuFragment : Fragment(), GroupAdapter.ItemListener, ListAdapter.ItemListener {
    private var _binding: MenuBinding? = null
    private val binding get() = _binding!!

    private lateinit var groupAdapter: GroupAdapter
    private lateinit var listAdapter: ListAdapter

    private var groupWidth = 0
    private var listWidth = 0
    private var focusGroupOnShow = false

    private lateinit var viewModel: MainViewModel

    fun requestFocusGroupOnShow() {
        focusGroupOnShow = true
    }

    override fun onCreateView(
        inflater: LayoutInflater, container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View {

        _binding = MenuBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        val context = requireActivity()
        val application = context.applicationContext as EtvApplication
        viewModel = ViewModelProvider(context)[MainViewModel::class.java]

        Log.i(TAG, "group size ${viewModel.groupModel.size()}")
        groupAdapter = GroupAdapter(
            context,
            binding.group,
            viewModel.groupModel,
        )
        binding.group.adapter = groupAdapter
        binding.group.layoutManager =
            LinearLayoutManager(context)
        groupWidth = application.px2Px(binding.group.layoutParams.width)
        binding.group.layoutParams.width = if (SP.compactMenu) {
            groupWidth * 2 / 3
        } else {
            groupWidth
        }
        groupAdapter.setItemListener(this)

        listAdapter = ListAdapter(
            context,
            binding.list,
            getList(),
        )
        binding.list.adapter = listAdapter
        binding.list.layoutManager =
            LinearLayoutManager(context)
        listWidth = application.px2Px(binding.list.layoutParams.width)
        binding.list.layoutParams.width = if (SP.compactMenu) {
            listWidth * 4 / 5
        } else {
            listWidth
        }
        listAdapter.setItemListener(this)

        binding.menu.setOnClickListener {
            hideSelf()
        }

//        groupAdapter.focusable(false)

        groupAdapter.focusable(true)
        listAdapter.focusable(true)

        onVisible()
    }

    private fun getList(): TVListModel? {
        if (!this::viewModel.isInitialized) {
            Log.e(TAG, "viewModel is not initialized")
            return null
        }

        // 如果不存在當前組，則切換到收藏組
        if (viewModel.groupModel.getCurrentList() == null) {
            viewModel.groupModel.setPosition(0)
        }

        return viewModel.groupModel.getCurrentList()
    }

    fun update() {
        view?.post {
            if (_binding == null) return@post
            groupAdapter.changed()

            getList()?.let {
                (binding.list.adapter as? ListAdapter)?.update(it)
            }
        }
    }

    fun updateSize() {
        view?.post {
            if (_binding == null) return@post
            binding.group.layoutParams.width = if (SP.compactMenu) {
                groupWidth * 2 / 3
            } else {
                groupWidth
            }

            binding.list.layoutParams.width = if (SP.compactMenu) {
                listWidth * 4 / 5
            } else {
                listWidth
            }
        }
    }

    fun updateList(position: Int) {
        if (!this::viewModel.isInitialized) {
            Log.e(TAG, "viewModel is not initialized")
            return
        }

        viewModel.groupModel.setPosition(position)
        SP.positionGroup = position

        if (_binding == null) return
        val adapter = binding.list.adapter as? ListAdapter ?: return
        viewModel.groupModel.getCurrentList()?.let {
            adapter.update(it)
        }
    }

    private fun hideSelf() {
        val main = activity as? MainActivity
        if (main != null) {
            main.hideMenuFragment()
        } else {
            activity?.supportFragmentManager?.beginTransaction()
                ?.hide(this)
                ?.commitAllowingStateLoss()
        }
    }

    override fun onItemFocusChange(listTVModel: TVListModel, hasFocus: Boolean) {
        if (hasFocus) {
            (binding.list.adapter as ListAdapter).update(listTVModel)
            (activity as MainActivity).menuActive()
        }
    }

    override fun onItemFocusChange(tvModel: TVModel, hasFocus: Boolean) {
        if (hasFocus) {
            (activity as MainActivity).menuActive()
        }
    }

    override fun onItemClicked(position: Int) {
        if (!this::viewModel.isInitialized) {
            Log.e(TAG, "viewModel is not initialized")
            return
        }
        val listModel = viewModel.groupModel.getTVListModel(position) ?: return
        val groupIdx = listModel.getGroupIndex()
        updateList(groupIdx)
        if (listModel.size() > 0) {
            val targetPos = if (viewModel.groupModel.positionPlayingValue == groupIdx) {
                listModel.positionPlayingValue
            } else {
                0
            }
            listAdapter.toPosition(targetPos)
        } else {
            showEmptyGroupToast(groupIdx)
        }
        (activity as? MainActivity)?.menuActive()
    }

    override fun onItemClicked(position: Int, type: String) {
        if (!this::viewModel.isInitialized) {
            Log.e(TAG, "viewModel is not initialized")
            return
        }

        viewModel.groupModel.setPositionPlaying()
        viewModel.groupModel.getCurrentList()?.let {
            it.setPosition(position)
            it.setPositionPlaying()
            it.getCurrent()?.setReady()
        }

        hideSelf()
    }

    private fun showEmptyGroupToast(groupIdx: Int) {
        if (groupIdx == 0) {
            R.string.favorites_empty.showToast()
        } else {
            R.string.group_empty.showToast()
        }
    }

    override fun onKey(keyCode: Int): Boolean {
        when (keyCode) {
            KeyEvent.KEYCODE_DPAD_RIGHT -> {
                if (listAdapter.itemCount == 0) {
                    showEmptyGroupToast(viewModel.groupModel.positionValue)
                    return true
                }

//                binding.group.visibility = GONE
//                groupAdapter.focusable(false)
//                listAdapter.focusable(true)

                if (viewModel.groupModel.positionPlayingValue == viewModel.groupModel.positionValue) {
                    viewModel.groupModel.getCurrentList()?.let {
                        listAdapter.toPosition(it.positionPlayingValue)
                    }
                } else {
                    listAdapter.toPosition(0)
                }

                return true
            }
        }
        return false
    }

    override fun onKey(listAdapter: ListAdapter, keyCode: Int): Boolean {
        when (keyCode) {
            KeyEvent.KEYCODE_DPAD_LEFT -> {
//                binding.group.visibility = VISIBLE
//                groupAdapter.focusable(true)
//                listAdapter.focusable(false)
                listAdapter.clear()
                groupAdapter.scrollToPositionAndSelect(viewModel.groupModel.positionValue)
                return true
            }
        }
        return false
    }

    fun onVisible() {
        if (_binding == null) return
        if (viewModel.groupModel.tvGroupValue.size < 2 || viewModel.groupModel.getAllList()
                ?.size() == 0
        ) {
            R.string.channel_not_exist.showToast()
            return
        }

        val position = viewModel.groupModel.positionPlayingValue
        if (position != viewModel.groupModel.positionValue) {
            updateList(position)
        }

        if (focusGroupOnShow) {
            focusGroupOnShow = false
            listAdapter.clear()
            viewModel.groupModel.getCurrentList()?.let {
                listAdapter.update(it)
            }
            groupAdapter.scrollToPositionAndSelect(position)
        } else {
            viewModel.groupModel.getCurrentList()?.let {
                listAdapter.toPosition(it.positionPlayingValue)
            }
        }

        (activity as? MainActivity)?.menuActive()
    }

    override fun onHiddenChanged(hidden: Boolean) {
        super.onHiddenChanged(hidden)
        if (!hidden) {
            onVisible()
        } else {
            if (this::viewModel.isInitialized) {
                val playing = viewModel.groupModel.positionPlayingValue
                if (viewModel.groupModel.positionValue != playing) {
                    viewModel.groupModel.setPosition(playing)
                }
            }
            view?.post {
                groupAdapter.visible = false
                listAdapter.visible = false
            }
        }
    }

    override fun onDestroyView() {
        super.onDestroyView()
        _binding = null
    }

    companion object {
        private const val TAG = "MenuFragment"
    }
}