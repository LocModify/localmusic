package com.ztrongz.localmusic

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

// Một danh sách phát đã lưu (hiện trong mục "Thư mục")
data class SavedPlaylist(val name: String, val uris: List<String>)

// Lưu / đọc các danh sách phát đã lưu bằng SharedPreferences (dạng JSON)
object PlaylistStore {
    private const val PREFS = "MusicAppPrefs"
    private const val KEY = "saved_playlists"

    fun getAll(context: Context): MutableList<SavedPlaylist> {
        val list = mutableListOf<SavedPlaylist>()
        val json = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY, null) ?: return list
        try {
            val arr = JSONArray(json)
            for (i in 0 until arr.length()) {
                val obj = arr.getJSONObject(i)
                val uriArr = obj.getJSONArray("uris")
                val uris = (0 until uriArr.length()).map { uriArr.getString(it) }
                list.add(SavedPlaylist(obj.getString("name"), uris))
            }
        } catch (e: Exception) {
            e.printStackTrace()
        }
        return list
    }

    private fun saveAll(context: Context, list: List<SavedPlaylist>) {
        val arr = JSONArray()
        list.forEach { p ->
            val obj = JSONObject()
            obj.put("name", p.name)
            obj.put("uris", JSONArray(p.uris))
            arr.put(obj)
        }
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString(KEY, arr.toString()).apply()
    }

    // Kiểm tra tên đã có chưa (không phân biệt hoa thường)
    fun exists(context: Context, name: String): Boolean =
        getAll(context).any { it.name.equals(name.trim(), ignoreCase = true) }

    // Trả về false (và KHÔNG lưu) nếu tên đã tồn tại
    fun add(context: Context, name: String, uris: List<String>): Boolean {
        if (exists(context, name)) return false
        val list = getAll(context)
        list.add(SavedPlaylist(name.trim(), uris))
        saveAll(context, list)
        return true
    }

    // Đổi tên thư mục. Trả về false nếu tên rỗng hoặc trùng với thư mục khác
    fun rename(context: Context, oldName: String, newName: String): Boolean {
        val n = newName.trim()
        if (n.isEmpty()) return false
        val list = getAll(context)
        val i = list.indexOfFirst { it.name == oldName }
        if (i == -1) return false
        if (list.indices.any { it != i && list[it].name.equals(n, ignoreCase = true) }) return false
        list[i] = SavedPlaylist(n, list[i].uris)
        saveAll(context, list)
        return true
    }

    // Thêm bài vào CUỐI thư mục (bài đã có thì bỏ qua). Trả về số bài thực sự được thêm
    fun addSongs(context: Context, folderName: String, uris: List<String>): Int {
        val list = getAll(context)
        val i = list.indexOfFirst { it.name == folderName }
        if (i == -1) return 0
        val toAdd = uris.filter { it !in list[i].uris }.distinct()
        if (toAdd.isEmpty()) return 0
        list[i] = SavedPlaylist(folderName, list[i].uris + toAdd)
        saveAll(context, list)
        return toAdd.size
    }

    // Bỏ nhiều bài khỏi thư mục cùng lúc (KHÔNG xóa khỏi thư viện)
    fun removeSongs(context: Context, folderName: String, uris: Set<String>) {
        val list = getAll(context)
        val i = list.indexOfFirst { it.name == folderName }
        if (i == -1) return
        list[i] = SavedPlaylist(folderName, list[i].uris.filter { it !in uris })
        saveAll(context, list)
    }

    // Lưu thứ tự các thư mục theo danh sách tên (sau khi kéo thả)
    fun reorder(context: Context, names: List<String>) {
        val all = getAll(context)
        val ordered = names.mapNotNull { n -> all.firstOrNull { it.name == n } }
        val rest = all.filter { p -> names.none { it == p.name } }   // phòng trường hợp thiếu
        saveAll(context, ordered + rest)
    }

    // Lưu thứ tự các bài trong 1 thư mục (sau khi kéo thả)
    fun setOrder(context: Context, folderName: String, uris: List<String>) {
        val list = getAll(context)
        val i = list.indexOfFirst { it.name == folderName }
        if (i == -1) return
        list[i] = SavedPlaylist(folderName, uris)
        saveAll(context, list)
    }

    // Bỏ 1 bài khỏi thư mục (KHÔNG xóa bài khỏi thư viện)
    fun removeSong(context: Context, folderName: String, uri: String) {
        val list = getAll(context)
        val i = list.indexOfFirst { it.name == folderName }
        if (i == -1) return
        list[i] = SavedPlaylist(folderName, list[i].uris.filter { it != uri })
        saveAll(context, list)
    }

    fun delete(context: Context, name: String) {
        val list = getAll(context)
        list.removeAll { it.name == name }
        saveAll(context, list)
    }
}


// Đọc / đổi trạng thái "Yêu thích" của một bài trong thư viện (cùng kho lưu với màn hình chính)
object FavoriteStore {
    private const val PREFS = "MusicAppPrefs"
    private const val KEY = "saved_tracks"

    fun isFavorite(context: Context, uri: String): Boolean {
        val json = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY, null) ?: return false
        return try {
            val arr = JSONArray(json)
            (0 until arr.length()).map { arr.getJSONObject(it) }
                .firstOrNull { it.optString("uri") == uri }?.optBoolean("isFavorite", false) ?: false
        } catch (e: Exception) {
            false
        }
    }

    // Trả về trạng thái mới, hoặc null nếu bài không nằm trong thư viện
    fun toggle(context: Context, uri: String): Boolean? {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val json = prefs.getString(KEY, null) ?: return null
        return try {
            val arr = JSONArray(json)
            for (i in 0 until arr.length()) {
                val obj = arr.getJSONObject(i)
                if (obj.optString("uri") == uri) {
                    val newState = !obj.optBoolean("isFavorite", false)
                    obj.put("isFavorite", newState)
                    prefs.edit().putString(KEY, arr.toString()).apply()
                    return newState
                }
            }
            null
        } catch (e: Exception) {
            null
        }
    }
}
