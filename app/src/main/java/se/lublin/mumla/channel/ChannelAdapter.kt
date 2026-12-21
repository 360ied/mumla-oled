/*
 * Copyright (C) 2014 Andrew Comminos
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with this program.  If not, see <http://www.gnu.org/licenses/>.
 */

package se.lublin.mumla.channel

import android.graphics.drawable.Drawable
import android.view.LayoutInflater
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.content.res.AppCompatResources
import se.lublin.humla.model.TalkState
import se.lublin.humla.state.UserInfo
import se.lublin.humla.state.textureCacheKey
import se.lublin.humla.voice.TalkActivity
import se.lublin.mumla.R
import se.lublin.mumla.drawable.CircleDrawable

/**
 * The overlay's user rows: one inflated row per user in [list]; a row is
 * rebound only when its user or talk state changed.
 */
class ChannelAdapter(private val list: LinearLayout) {
    private val mAvatarCache = AvatarCache()

    fun submit(users: List<UserInfo>, talkActivity: TalkActivity, selfSession: Int?) {
        mAvatarCache.retainOnly(users.mapTo(HashSet()) { it.session })
        val inflater = LayoutInflater.from(list.context)
        while (list.childCount > users.size) list.removeViewAt(list.childCount - 1)
        while (list.childCount < users.size) list.addView(inflater.inflate(R.layout.overlay_user_row, list, false))
        for ((index, user) in users.withIndex()) {
            val row = list.getChildAt(index)
            val talkState = if (talkActivity.selfTalking && user.session == selfSession) {
                TalkState.TALKING
            } else {
                talkActivity.users[user.session] ?: TalkState.PASSIVE
            }
            val bound = user to talkState
            if (row.tag == bound) continue
            row.tag = bound
            row.findViewById<TextView>(R.id.user_row_name).text = user.name
            row.findViewById<ImageView>(R.id.user_row_state).setImageDrawable(talkStateDrawable(user, talkState))
        }
    }

    private fun talkStateDrawable(user: UserInfo, talkState: TalkState): Drawable? {
        val context = list.context
        val res = when {
            user.selfDeafened -> R.drawable.outline_circle_deafened
            user.deafened -> R.drawable.outline_circle_server_deafened
            user.selfMuted -> R.drawable.outline_circle_muted
            user.muted -> R.drawable.outline_circle_server_muted
            user.suppressed -> R.drawable.outline_circle_suppressed
            talkState == TalkState.TALKING || talkState == TalkState.SHOUTING || talkState == TalkState.WHISPERING ->
                R.drawable.outline_circle_talking_on
            else -> {
                val bitmap = mAvatarCache.get(user.session, user.textureCacheKey(), user.texture?.toByteArray())
                if (bitmap != null) return CircleDrawable(context.resources, bitmap)
                R.drawable.outline_circle_talking_off
            }
        }
        return AppCompatResources.getDrawable(context, res)
    }

    fun clear() {
        list.removeAllViews()
        mAvatarCache.clear()
    }
}
