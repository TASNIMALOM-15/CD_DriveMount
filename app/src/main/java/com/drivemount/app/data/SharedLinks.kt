package com.drivemount.app.data

/** Turns a cloud "share link" into a direct media URL when the provider allows it. */
object SharedLinks {
    private val driveFile = Regex("drive\\.google\\.com/file/d/([\\w-]+)")
    private val driveOpen = Regex("drive\\.google\\.com/open\\?(?:[^#]*&)?id=([\\w-]+)")

    /** Direct streamable URL, or null when the link has to be opened in a browser (OneDrive, Mega, etc.). */
    fun direct(link: String): String? {
        val u = link.trim()
        if (!u.startsWith("http://") && !u.startsWith("https://")) return null
        (driveFile.find(u) ?: driveOpen.find(u))?.let {
            return "https://drive.usercontent.google.com/download?id=${it.groupValues[1]}&export=download&confirm=t"
        }
        if (u.contains("dropbox.com/")) {
            val clean = u.replace(Regex("[?&]dl=\\d"), "").replace("www.dropbox.com", "dl.dropboxusercontent.com")
            return clean
        }
        return null
    }
}
