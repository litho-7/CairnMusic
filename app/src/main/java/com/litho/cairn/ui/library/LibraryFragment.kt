package com.litho.cairn.ui.library

import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.fragment.app.Fragment
import androidx.viewpager2.adapter.FragmentStateAdapter
import com.google.android.material.tabs.TabLayoutMediator
import com.litho.cairn.MainActivity
import com.litho.cairn.R
import com.litho.cairn.databinding.FragmentLibraryBinding

class LibraryFragment : Fragment() {

    private var _binding: FragmentLibraryBinding? = null
    private val binding get() = _binding!!

    private var tabMediator: TabLayoutMediator? = null

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?
    ): View {
        _binding = FragmentLibraryBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)

        val titles = listOf(
            getString(R.string.tab_songs),
            getString(R.string.tab_albums),
            getString(R.string.tab_artists),
            getString(R.string.tab_folders)
        )

        binding.viewPager.adapter = object : FragmentStateAdapter(this) {
            override fun getItemCount(): Int = 4
            override fun createFragment(position: Int): Fragment = LibraryTabFragment.newInstance(position)
        }
        binding.viewPager.offscreenPageLimit = 1

        tabMediator = TabLayoutMediator(binding.tabLayout, binding.viewPager) { tab, pos ->
            tab.text = titles[pos]
        }.also { it.attach() }

        binding.btnGrantPermission.setOnClickListener {
            (activity as? MainActivity)?.requestAudioPermissionAndScan()
        }
        updatePermissionBanner()
    }

    override fun onResume() {
        super.onResume()
        updatePermissionBanner()
    }

    fun updatePermissionBanner() {
        val main = activity as? MainActivity ?: return
        val binding = _binding ?: return
        binding.permissionBanner.visibility = if (main.hasAudioPermission()) View.GONE else View.VISIBLE
    }

    override fun onDestroyView() {
        tabMediator?.detach()
        tabMediator = null
        _binding = null
        super.onDestroyView()
    }
}
