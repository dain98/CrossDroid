package de.radicalfishgames.crosscode.features

import android.webkit.JavascriptInterface
import de.radicalfishgames.crosscode.GameActivity
import de.radicalfishgames.crosscode.GameWebViewClient
import de.radicalfishgames.crosscode.GameWrapper
import java.util.UUID

internal class AchievementFeature(
    gameWrapper: GameWrapper,
    hostActivity: GameActivity,
    private val onEarned: (String) -> Unit
) : Feature(gameWrapper, hostActivity) {

    // addJavascriptInterface is visible in every frame; only the local main document gets the nonce.
    @Volatile private var pageNonce: String? = null

    override fun onPreGamePageLoad() {
        gameWrapper.exposeJSInterface(this, "CAAchievements")
    }

    override fun onGamePageStarted() {
        pageNonce = null
    }

    @JavascriptInterface
    fun earned(nonce: String?, steamID: String?) {
        if (nonce != null && nonce == pageNonce && steamID != null) {
            onEarned(steamID)
        }
    }

    override fun onPostGamePageLoad() {
        val nonce = UUID.randomUUID().toString()
        pageNonce = nonce
        runJS("""
            (function (nonce) {
                if (window !== window.top || location.origin !== '$ORIGIN') return;
                ig.module('crossandroid.achievements')
                    .requires('game.feature.achievements.achievements')
                    .defines(function () {
                        // Unlike Greenworks activation, new trophy notifications don't require desktop mode.
                        // Remember restored feats without reporting them, even if a notification is delayed.
                        var seen = new Set();
                        sc.TrophyManager.inject({
                            onStorageGlobalLoad: function (globals) {
                                var feats = globals.feats;
                                if (feats) {
                                    for (var key in feats) if (feats[key]) seen.add(key);
                                }
                                return this.parent.apply(this, arguments);
                            },
                            _notifyNewTrophy: function (key) {
                                var result = this.parent.apply(this, arguments);
                                if (seen.has(key)) return result;
                                seen.add(key);
                                var model = sc.model;
                                if (!model || model.isTitle() || model.isLoadGame() || model.isLoading()) return result;
                                var trophy = this.getTrophy(key);
                                if (trophy && typeof trophy.steamID === 'string') {
                                    CAAchievements.earned(nonce, trophy.steamID);
                                }
                                return result;
                            }
                        });
                    });
            })('$nonce');
        """.trimIndent())
    }

    private companion object {
        const val ORIGIN = "${GameWebViewClient.VIRTUAL_ORIGIN_SCHEME}://${GameWebViewClient.VIRTUAL_ORIGIN_DOMAIN}"
    }
}
