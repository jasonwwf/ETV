package com.etv.tv

import android.os.Bundle
import android.text.Editable
import android.text.TextWatcher
import android.view.KeyEvent
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.EditText
import android.widget.FrameLayout
import androidx.fragment.app.DialogFragment
import androidx.lifecycle.ViewModelProvider
import androidx.recyclerview.widget.LinearLayoutManager
import com.etv.tv.databinding.SearchDialogBinding
import com.etv.tv.models.TVModel

/**
 * 频道搜索对话框：输入关键字，过滤 group/name/title/description 包含匹配的频道列表。
 * 遥控器长按 OK 键可弹出 Android TV 输入法。
 */
class SearchDialog : DialogFragment() {

    private var _binding: SearchDialogBinding? = null
    private val binding get() = _binding!!

    private lateinit var viewModel: MainViewModel
    private var results: MutableList<TVModel> = mutableListOf()
    private var keyword = ""

    override fun onCreateView(
        inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?
    ): View {
        _binding = SearchDialogBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        dialog?.window?.apply {
            setBackgroundDrawable(android.graphics.drawable.ColorDrawable(android.graphics.Color.TRANSPARENT))
            setLayout(
                (resources.displayMetrics.widthPixels * 0.72).toInt(),
                (resources.displayMetrics.heightPixels * 0.78).toInt()
            )
        }

        viewModel = ViewModelProvider(requireActivity())[MainViewModel::class.java]

        binding.searchInput.addTextChangedListener(object : TextWatcher {
            override fun afterTextChanged(s: Editable?) {
                keyword = s?.toString()?.trim().orEmpty()
                filter()
            }
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
        })

        binding.searchInput.setOnKeyListener { _, keyCode, _ ->
            if (keyCode == KeyEvent.KEYCODE_ENTER || keyCode == KeyEvent.KEYCODE_DPAD_CENTER) {
                if (results.isNotEmpty()) {
                    playResult(results[0])
                    true
                } else false
            } else false
        }

        binding.resultList.layoutManager = LinearLayoutManager(requireContext())
        binding.resultList.adapter = SearchResultAdapter(results) { pos ->
            playResult(results[pos])
        }
        binding.resultList.visibility = View.GONE
        binding.resultEmpty.visibility = View.VISIBLE

        // 自动聚焦搜索框，唤起 Android TV 输入法
        binding.searchInput.requestFocus()
        binding.searchInput.postDelayed({
            binding.searchInput.showSoftInputOnFocus = true
            // 尝试弹输入法（Android TV 上不一定成功，但按遥控器 OK 键可以弹出）
            val imm = requireContext().getSystemService(android.content.Context.INPUT_METHOD_SERVICE) as? android.view.inputmethod.InputMethodManager
            imm?.showSoftInput(binding.searchInput, android.view.inputmethod.InputMethodManager.SHOW_IMPLICIT)
        }, 100)

        binding.root.setOnClickListener { dismiss() }
    }

    private fun filter() {
        results.clear()
        if (keyword.isEmpty()) {
            binding.resultList.visibility = View.GONE
            binding.resultEmpty.text = getString(R.string.search_hint)
            binding.resultEmpty.visibility = View.VISIBLE
            (binding.resultList.adapter as? SearchResultAdapter)?.notifyDataSetChanged()
            return
        }
        val k = keyword.lowercase()
        for (tvm in viewModel.listModel) {
            val t = tvm.tv
            if (t.name.lowercase().contains(k) ||
                t.title.lowercase().contains(k) ||
                t.group.lowercase().contains(k) ||
                t.description?.lowercase()?.contains(k) == true
            ) {
                results.add(tvm)
            }
        }
        binding.resultEmpty.text = getString(R.string.search_results_count, results.size)
        binding.resultList.visibility = if (results.isNotEmpty()) View.VISIBLE else View.GONE
        binding.resultEmpty.visibility = if (results.isEmpty()) View.VISIBLE else View.GONE
        (binding.resultList.adapter as? SearchResultAdapter)?.notifyDataSetChanged()
    }

    private fun playResult(tvModel: TVModel) {
        // 找到这个 tvModel 在全部频道列表里的位置然后 play
        val idx = viewModel.listModel.indexOfFirst {
            it.tv.group == tvModel.tv.group && it.tv.name == tvModel.tv.name
        }
        if (idx >= 0) {
            (requireActivity() as MainActivity).play(idx)
        }
        dismiss()
    }

    override fun onDestroyView() {
        super.onDestroyView()
        _binding = null
    }
}
