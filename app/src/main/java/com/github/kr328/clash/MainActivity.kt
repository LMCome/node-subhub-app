package com.github.kr328.clash

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.os.PersistableBundle
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.result.contract.ActivityResultContracts.RequestPermission
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.core.content.pm.ShortcutInfoCompat
import androidx.core.content.pm.ShortcutManagerCompat
import androidx.core.graphics.drawable.IconCompat
import androidx.lifecycle.lifecycleScope
import com.github.kr328.clash.common.constants.Intents
import com.github.kr328.clash.common.log.Log
import com.github.kr328.clash.common.util.intent
import com.github.kr328.clash.common.util.ticker
import com.github.kr328.clash.design.MainDesign
import com.github.kr328.clash.design.ui.ToastDuration
import com.github.kr328.clash.service.DefaultSubscription
import com.github.kr328.clash.service.NodeTimeStore
import com.github.kr328.clash.service.model.Profile
import com.github.kr328.clash.util.AppUpdater
import com.github.kr328.clash.util.startClashService
import com.github.kr328.clash.util.stopClashService
import com.github.kr328.clash.util.withClash
import com.github.kr328.clash.util.withProfile
import com.github.kr328.clash.core.bridge.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.TimeUnit
import com.github.kr328.clash.design.R as DesignR

class MainActivity : BaseActivity<MainDesign>() {
    @Volatile
    private var defaultProfileImporting = false

    @Volatile
    private var subscriptionUpdating = false

    private var foregroundCheckRunning = false

    override suspend fun main() {
        val design = MainDesign(this)

        design.setFooter(
            getString(
                DesignR.string.app_footer,
                packageManager.getPackageInfo(packageName, 0).versionName
            )
        )

        lifecycleScope.launch {
            defaultProfileImporting = true
            try {
                ensureDefaultProfile()
            } finally {
                defaultProfileImporting = false
            }
            design.fetch()
        }

        setContentDesign(design)

        design.fetch()

        val ticker = ticker(TimeUnit.SECONDS.toMillis(1))

        while (isActive) {
            select<Unit> {
                events.onReceive {
                    when (it) {
                        Event.ActivityStart -> {
                            design.fetch()
                            lifecycleScope.launch { AppUpdater.handlePendingInstall(this@MainActivity) }
                            lifecycleScope.launch { onAppForegrounded() }
                        }
                        Event.ServiceRecreated,
                        Event.ClashStop, Event.ClashStart,
                        Event.ProfileLoaded, Event.ProfileChanged -> design.fetch()
                        else -> Unit
                    }
                }
                design.requests.onReceive {
                    when (it) {
                        MainDesign.Request.ToggleStatus -> {
                            if (clashRunning)
                                stopClashService()
                            else
                                design.startClash()
                        }
                        MainDesign.Request.OpenProxy ->
                            startActivity(ProxyActivity::class.intent)
                        MainDesign.Request.OpenProfiles ->
                            startActivity(ProfilesActivity::class.intent)
                        MainDesign.Request.OpenProviders ->
                            startActivity(ProvidersActivity::class.intent)
                        MainDesign.Request.OpenLogs -> {
                            if (LogcatService.running) {
                                startActivity(LogcatActivity::class.intent)
                            } else {
                                startActivity(LogsActivity::class.intent)
                            }
                        }
                        MainDesign.Request.OpenSettings ->
                            startActivity(SettingsActivity::class.intent)
                        MainDesign.Request.OpenHelp ->
                            startActivity(HelpActivity::class.intent)
                        MainDesign.Request.OpenAbout ->
                            design.showAbout(queryAppVersionName())
                    }
                }
                if (clashRunning) {
                    ticker.onReceive {
                        design.fetchTraffic()
                    }
                }
            }
        }
    }

    private suspend fun MainDesign.fetch() {
        setClashRunning(clashRunning)

        val state = withClash {
            queryTunnelState()
        }
        val providers = withClash {
            queryProviders()
        }

        setMode(state.mode)
        setHasProviders(providers.isNotEmpty())

        withProfile {
            val active = queryActive()

            setProfileName(active?.name)
            val updatedAt = active?.let { NodeTimeStore.read(this@MainActivity, it.uuid) ?: it.updatedAt }
            setProfileSubtext(
                when {
                    active != null && subscriptionUpdating -> getString(
                        DesignR.string.format_profile_updating,
                        active.name
                    )
                    active != null && updatedAt != null && updatedAt > 0L -> getString(
                        DesignR.string.format_profile_updated,
                        active.name,
                        SimpleDateFormat("M月d日 HH:mm", Locale.getDefault()).format(Date(updatedAt))
                    )
                    active != null -> getString(DesignR.string.profile_never_updated, active.name)
                    defaultProfileImporting -> getString(DesignR.string.profile_initializing)
                    else -> null
                }
            )
        }
    }

    private suspend fun ensureDefaultProfile() {
        try {
            val all = withProfile { queryAll() }
            val existing = all.firstOrNull { it.source == DefaultSubscription.PRIMARY_URL }

            // 已就绪：已导入、无待提交修改、间隔正确
            if (existing != null && existing.imported && !existing.pending &&
                existing.interval == DefaultSubscription.UPDATE_INTERVAL_MS
            ) {
                // 仅在没有激活配置时才自动选中，不抢用户手动选的其他配置
                if (all.none { it.active }) {
                    withProfile { setActive(existing) }
                }
                return
            }

            val name = existing?.name?.takeIf { it.isNotBlank() }
                ?: getString(DesignR.string.default_profile_name)
            val uuid = existing?.uuid ?: withProfile {
                create(Profile.Type.Url, name, DefaultSubscription.PRIMARY_URL, null)
            }

            withProfile {
                patch(
                    uuid,
                    name,
                    DefaultSubscription.PRIMARY_URL,
                    DefaultSubscription.UPDATE_INTERVAL_MS,
                    existing?.ageSecretKey
                )
            }
            withProfile {
                commit(uuid, null)
            }

            val profile = withProfile { queryByUUID(uuid) }
            val hasActive = withProfile { queryActive() } != null

            if (profile != null && profile.imported && !hasActive) {
                withProfile { setActive(profile) }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w("Ensure default profile failed: $e", e)

            withContext(Dispatchers.Main) {
                design?.showToast(DesignR.string.subscription_init_failed, ToastDuration.Long)
            }
        }
    }

    private suspend fun onAppForegrounded() {
        if (foregroundCheckRunning) return
        foregroundCheckRunning = true
        try {
            // 先检查 App 版本：有新版就弹强制更新窗，此时先不更新节点
            val hasAppUpdate = AppUpdater.checkAndUpdate(this)
            if (hasAppUpdate) return
            // 再检查每日节点订阅
            updateSubscriptionOnForeground()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w("Foreground check failed: $e", e)
        } finally {
            foregroundCheckRunning = false
        }
    }

    private suspend fun updateSubscriptionOnForeground() {
        if (subscriptionUpdating) return

        try {
            val active = withProfile { queryActive() } ?: return

            if (active.type != Profile.Type.Url || !active.imported) return
            if (active.source != DefaultSubscription.PRIMARY_URL) return

            subscriptionUpdating = true
            design?.fetch()

            var failed = false
            try {
                withProfile { updateSilently(active.uuid) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                failed = true
                Log.w("Auto subscription update failed: $e", e)
            } finally {
                subscriptionUpdating = false
            }

            design?.fetch()

            if (failed) {
                withContext(Dispatchers.Main) {
                    design?.showToast(DesignR.string.subscription_update_failed, ToastDuration.Long)
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            subscriptionUpdating = false
            Log.w("Auto subscription update failed: $e", e)
        }
    }

    private suspend fun MainDesign.fetchTraffic() {
        withClash {
            setForwarded(queryTrafficTotal())
        }
    }

    private suspend fun MainDesign.startClash() {
        val active = withProfile { queryActive() }

        if (active == null || !active.imported) {
            showToast(DesignR.string.no_profile_selected, ToastDuration.Long) {
                setAction(DesignR.string.profiles) {
                    startActivity(ProfilesActivity::class.intent)
                }
            }

            return
        }

        val vpnRequest = startClashService()

        try {
            if (vpnRequest != null) {
                val result = startActivityForResult(
                    ActivityResultContracts.StartActivityForResult(),
                    vpnRequest
                )

                if (result.resultCode == RESULT_OK)
                    startClashService()
            }
        } catch (e: Exception) {
            design?.showToast(DesignR.string.unable_to_start_vpn, ToastDuration.Long)
        }
    }

    private suspend fun queryAppVersionName(): String {
        return withContext(Dispatchers.IO) {
            packageManager.getPackageInfo(packageName, 0).versionName + "\n" + Bridge.nativeCoreVersion().replace("_", "-")
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val requestPermissionLauncher =
                registerForActivityResult(RequestPermission()
                ) { isGranted: Boolean ->
                }
            if (ContextCompat.checkSelfPermission(
                    this,
                    android.Manifest.permission.POST_NOTIFICATIONS
                ) != PackageManager.PERMISSION_GRANTED) {
                requestPermissionLauncher.launch(android.Manifest.permission.POST_NOTIFICATIONS)
            }
        }
        setupShortcuts()
    }

    override fun onDestroy() {
        AppUpdater.onActivityDestroyed(this)
        super.onDestroy()
    }

    private fun setupShortcuts() {
        // Skip dynamic shortcut setup when the app icon is hidden.
        if (uiStore.hideAppIcon) return

        val flags = Intent.FLAG_ACTIVITY_NEW_TASK or
            Intent.FLAG_ACTIVITY_EXCLUDE_FROM_RECENTS or
            Intent.FLAG_ACTIVITY_NO_ANIMATION

        val toggle = ShortcutInfoCompat.Builder(this, "toggle_clash")
            .setShortLabel(getString(DesignR.string.shortcut_toggle_short))
            .setLongLabel(getString(DesignR.string.shortcut_toggle_long))
            .setIcon(IconCompat.createWithResource(this, R.drawable.ic_toggle_all))
            .setIntent(
                Intent(Intents.ACTION_TOGGLE_CLASH)
                    .setClassName(this, ExternalControlActivity::class.java.name)
                    .addFlags(flags)
            )
            .setRank(0)
            .build()

        val start = ShortcutInfoCompat.Builder(this, "start_clash")
            .setShortLabel(getString(DesignR.string.shortcut_start_short))
            .setLongLabel(getString(DesignR.string.shortcut_start_long))
            .setIcon(IconCompat.createWithResource(this, R.drawable.ic_toggle_on))
            .setIntent(
                Intent(Intents.ACTION_START_CLASH)
                    .setClassName(this, ExternalControlActivity::class.java.name)
                    .addFlags(flags)
            )
            .setRank(1)
            .build()

        val stop = ShortcutInfoCompat.Builder(this, "stop_clash")
            .setShortLabel(getString(DesignR.string.shortcut_stop_short))
            .setLongLabel(getString(DesignR.string.shortcut_stop_long))
            .setIcon(IconCompat.createWithResource(this, R.drawable.ic_toggle_off))
            .setIntent(
                Intent(Intents.ACTION_STOP_CLASH)
                    .setClassName(this, ExternalControlActivity::class.java.name)
                    .addFlags(flags)
            )
            .setRank(2)
            .build()

        ShortcutManagerCompat.setDynamicShortcuts(this, listOf(toggle, start, stop))
    }
}
