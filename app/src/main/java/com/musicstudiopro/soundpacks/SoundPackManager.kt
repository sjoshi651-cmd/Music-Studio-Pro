package com.musicstudiopro.soundpacks

import android.content.Context
import java.io.File
import java.io.InputStream
import java.net.URL
import javax.net.ssl.HttpsURLConnection
import java.security.MessageDigest
import org.json.JSONObject

/** Catalog must be bundled or obtained from an independently trusted source. */
class SoundPackManager(private val context: Context) {
    private val internal = File(context.filesDir, "soundpacks")
    private fun sdDirectories() = context.getExternalFilesDirs(null).filterNotNull()
        .filter { android.os.Environment.isExternalStorageRemovable(it) &&
            android.os.Environment.getExternalStorageState(it)==android.os.Environment.MEDIA_MOUNTED }
        .map { File(it,"soundpacks") }
    private fun directories() = listOf(internal)+sdDirectories()
    private fun destination():File {
        val dir=if(com.musicstudiopro.RoformerModelStore(context).preferSd())
            sdDirectories().firstOrNull() ?: error("Selected SD card unavailable") else internal
        check(dir.isDirectory || dir.mkdirs())
        return dir
    }
    data class Pack(val id: String, val version: Int, val url: String,
                    val sha256: String, val bytes: Long, val license: String)
    fun parseCatalog(json: String): List<Pack> {
        val entries = JSONObject(json).getJSONArray("packs")
        return (0 until entries.length()).map { i ->
            val p = entries.getJSONObject(i)
            Pack(p.getString("id"), p.getInt("version"), p.getString("url"),
                p.getString("sha256"), p.getLong("bytes"), p.getString("license"))
        }
    }
    fun installed(): List<File> = directories().flatMap { root ->
        if(!root.isDirectory) emptyList() else {
            val pending=java.util.ArrayDeque<File>();pending.add(root)
            val files=mutableListOf<File>()
            while(pending.isNotEmpty()) {
                val dir=pending.removeFirst()
                dir.listFiles().orEmpty().forEach { child ->
                    if(child.canonicalFile==File(dir.canonicalFile,child.name)) {
                        if(child.isDirectory)pending.add(child)
                        else if(child.isFile && child.extension.equals("sf2",true))files.add(child)
                    }
                }
            }
            files
        }
    }.sortedWith(compareBy<File>({it.name.lowercase(java.util.Locale.ROOT)},{it.absolutePath}))

    fun displayName(file:File):String {
        val root=directories().firstOrNull {file.absolutePath.startsWith(it.absolutePath+"/")}
        return if(root==null)file.name else file.relativeTo(root).path
    }
    private fun safeName(raw:String):String {
        val name=raw.trim()
        require(name.length in 1..120 && !name.startsWith(".") && name.none {it.isISOControl() || it in "/\\:*?\"<>|"} && name.toByteArray(Charsets.UTF_8).size<=220) {"Invalid name"}
        return name
    }
    @Synchronized fun createImportFolder(requestedName:String):File {
        val name=safeName(requestedName)
        val root=destination()
        val target=File(root,name)
        require(!target.exists() && root.listFiles().orEmpty().none {it.name.equals(name,true)}) {"Folder name already exists"}
        check(target.mkdir()) {"Cannot create SoundFont folder"}
        return target
    }
    @Synchronized fun importNamed(input:InputStream,originalName:String,requestedName:String,folder:File?=null):File {
        val raw=requestedName.trim()
        val stem=safeName(if(raw.endsWith(".sf2",true))raw.dropLast(4) else raw)
        val reserved=SoundFontPresets.isReservedName(originalName)
        val name=if(reserved && !SoundFontPresets.isReservedName(stem)) "sscanindia-"+stem else stem
        val directory=folder ?: destination()
        require(directory.isDirectory && directories().any {root->
            directory.canonicalFile==root.canonicalFile || directory.canonicalPath.startsWith(root.canonicalPath+"/")
        }) {"Invalid SoundFont folder"}
        return save(input,name,null,null,directory,folder==null)
    }
    @Synchronized fun createImportSubfolder(parent:File,requestedName:String):File {
        val name=safeName(requestedName)
        require(parent.isDirectory && directories().any {parent.canonicalPath.startsWith(it.canonicalPath+"/")}) {"Invalid SoundFont folder"}
        val child=File(parent,name)
        require(!child.exists() && parent.listFiles().orEmpty().none {it.name.equals(name,true)}) {"Folder name already exists"}
        check(child.mkdir()) {"Cannot create subfolder"}
        return child
    }

    /** Only the installed private copy may be changed; never the imported document. */
    private fun managed(source: File): File {
        val file = installed().firstOrNull { it.absolutePath == source.absolutePath }
            ?: error("SoundFont is no longer installed")
        require(file.canonicalFile.parentFile == file.parentFile?.canonicalFile &&
            file.canonicalFile.name == file.name) { "Invalid managed SoundFont path" }
        return file
    }

    @Synchronized fun rename(source: File, requestedName: String): File {
        val file = managed(source)
        val raw = requestedName.trim()
        val stem = if (raw.endsWith(".sf2", true)) raw.dropLast(4).trim() else raw
        require(stem.length in 1..80 && !stem.startsWith(".") &&
            stem.all { it.isLetterOrDigit() || it in " _().-" }) { "Invalid SoundFont name" }
        val reserved = SoundFontPresets.isReservedName(file.name)
        val name = if (reserved && !SoundFontPresets.isReservedName(stem)) "sscanindia-$stem.sf2" else "$stem.sf2"
        if (name == file.name) return file
        val target = File(file.parentFile, name)
        require(!target.exists() && installed().none { it.name.equals(name, true) }) { "SoundFont name already exists" }
        if (reserved) {
            val registry = ReservedSoundFonts(context)
            registry.rememberNamed(file.name, registry.digest(file))
        }
        check(file.renameTo(target)) { "Cannot rename SoundFont" }
        // Favorite preferences are independent of project recipes.
        runCatching { FavoritePresetStore(context).renamed(file,target) }
        return target
    }

    @Synchronized fun uninstall(source: File): String {
        val file = managed(source)
        if (SoundFontPresets.isReservedName(file.name)) {
            val registry = ReservedSoundFonts(context)
            registry.rememberNamed(file.name, registry.digest(file))
        }
        check(file.delete()) { "Cannot uninstall SoundFont" }
        runCatching { FavoritePresetStore(context).removed(file) }
        return file.name
    }

    data class UninstallResult(val removed:List<String>,val failed:List<String>)
    /** Each selected private copy is checked independently. Report partial failures honestly. */
    @Synchronized fun uninstallSelected(sources:Collection<File>):UninstallResult {
        val removed=mutableListOf<String>();val failed=mutableListOf<String>()
        for(source in sources.distinctBy { it.absolutePath }) {
            try { removed.add(uninstall(source)) }
            catch(e:Exception) { failed.add(source.name+": "+(e.message ?: "Cannot uninstall")) }
        }
        return UninstallResult(removed,failed)
    }

    /** Blocking IO: invoke from a worker thread, after explicit user approval. */
    @Synchronized fun download(pack: Pack): File {
        require(pack.id.matches(Regex("[a-zA-Z0-9_-]{1,80}")))
        require(pack.version > 0 && pack.license.isNotBlank())
        require(pack.sha256.matches(Regex("[a-fA-F0-9]{64}")))
        require(pack.bytes in 12L..MAX_BYTES)
        val url = URL(pack.url)
        require(url.protocol == "https" && url.userInfo == null)
        val connection = url.openConnection() as HttpsURLConnection
        connection.instanceFollowRedirects = false
        connection.connectTimeout = 15000
        connection.readTimeout = 30000
        try {
            check(connection.responseCode == 200) { "HTTP " + connection.responseCode }
            return connection.inputStream.use {
                val prefix = if (SoundFontPresets.isReservedName(pack.id) ||
                    SoundFontPresets.isReservedName(java.net.URLDecoder.decode(url.path, "UTF-8"))) "sscanindia-" else ""
                save(it, prefix + pack.id + "-" + pack.version, pack.bytes, pack.sha256)
            }
        } finally { connection.disconnect() }
    }
    @Synchronized fun importLocal(input: InputStream, id: String, originalName: String = id): File {
        require(id.matches(Regex("[a-zA-Z0-9_-]{1,80}")))
        val prefix = if (SoundFontPresets.isReservedName(originalName)) "sscanindia-" else ""
        return save(input, "local-" + prefix + id, null, null)
    }
    /** Installs only the exact required SF2, with every required preset verified BEFORE
     * committing a new managed copy. Never renames or overwrites an existing bank. */
    @Synchronized fun installRestoreSoundFont(input:InputStream,sha256:String,bytes:Long?,
        presets:Set<Pair<Int,Int>>,cancelled:()->Boolean={false}):File {
        require(sha256.matches(Regex("[a-f0-9]{64}")) && !ReservedSoundFonts.isReservedDigest(sha256))
        require(bytes==null || bytes in 12L..MAX_BYTES){"Invalid required SoundFont size"}
        require(presets.isNotEmpty() && presets.none{it.first==128}){"No compatible required presets"}
        val name="restore-"+sha256.take(16)+"-"+java.util.UUID.randomUUID().toString().take(8)
        return save(input,name,bytes,sha256,validate={temp ->
            require(ReservedSoundFonts(context).allows(temp,cancelled)){"Required SoundFont is excluded from standard replacement"}
            val found=SoundFontPresets.read(temp).map{it.bank to it.program}.toSet()
            val missing=presets-found
            require(missing.isEmpty()){"Required preset missing: "+missing.joinToString{ "bank ${it.first}, program ${it.second}" }}
        },cancelled=cancelled)
    }
    @Synchronized fun copyToSelectedStorage(source:File):File {
        require(installed().any { it.canonicalFile==source.canonicalFile })
        require(source.length() in 12L..MAX_BYTES)
        fun digest(file:File):String {
            val md=MessageDigest.getInstance("SHA-256")
            file.inputStream().use { input ->
                val buffer=ByteArray(65536)
                while(true){val n=input.read(buffer);if(n<0)break;md.update(buffer,0,n)}
            }
            return md.digest().joinToString("") { "%02x".format(it.toInt() and 255) }
        }
        val hash=digest(source)
        val root=directories().first {source.canonicalPath.startsWith(it.canonicalPath+"/")}
        val directory=destination()
        val relative=source.relativeTo(root)
        val target=File(directory,relative.path)
        val parent=requireNotNull(target.parentFile)
        require(parent.canonicalPath==directory.canonicalPath || parent.canonicalPath.startsWith(directory.canonicalPath+"/")) {"Invalid destination folder"}
        check(parent.isDirectory || parent.mkdirs())
        if(target.exists()){
            require(target.length()==source.length() && digest(target)==hash) {"Conflicting destination file"}
            return target
        }
        require(directory.usableSpace>=source.length()) {"Insufficient storage"}
        val temp=File.createTempFile("pack-copy-",".part",parent)
        try {
            source.inputStream().use { input -> temp.outputStream().use { output -> input.copyTo(output) } }
            require(temp.length()==source.length() && digest(temp)==hash) {"Copy verification failed"}
            val header=ByteArray(12)
            java.io.DataInputStream(temp.inputStream()).use { it.readFully(header) }
            require(String(header,0,4,Charsets.US_ASCII)=="RIFF" && String(header,8,4,Charsets.US_ASCII)=="sfbk")
            check(!target.exists() && temp.renameTo(target))
            return target
        } finally { temp.delete() }
    }
    private fun save(input: InputStream, name: String, expected: Long?, hash: String?, directory:File=destination(), globalUnique:Boolean=true,validate:(File)->Unit={},cancelled:()->Boolean={false}): File {
        val requested = File(directory, name + ".sf2")
        fun exists(name:String)=if(globalUnique) installed().any {it.name.equals(name,true)} else directory.listFiles().orEmpty().any {it.name.equals(name,true)}
        check(!exists(requested.name)) { "Sound pack already exists" }
        require(expected == null || directory.usableSpace >= expected) { "Insufficient storage" }
        val temp = File.createTempFile("pack-", ".part", directory)
        try {
            val digest = MessageDigest.getInstance("SHA-256")
            var total = 0L
            temp.outputStream().use { out ->
                val buffer = ByteArray(65536)
                while (true) {
                    if(cancelled())throw java.util.concurrent.CancellationException()
                    val n = input.read(buffer)
                    if (n < 0) break
                    total += n
                    require(total <= (expected ?: MAX_BYTES)) { "SoundFont exceeds the 1.5 GB limit or declared size" }
                    require(directory.usableSpace >= n.toLong()) { "Insufficient storage" }
                    digest.update(buffer, 0, n)
                    out.write(buffer, 0, n)
                    com.musicstudiopro.ProcessingProgress.report("Writing SoundFont",total,expected ?: 0L)
                }
            }
            require(expected == null || total == expected) { "Size mismatch" }
            com.musicstudiopro.ProcessingProgress.report("Verifying SoundFont")
            val actual = digest.digest().joinToString("") { "%02x".format(it.toInt() and 255) }
            require(hash == null || actual.equals(hash, true)) { "SHA-256 mismatch" }
            val header = ByteArray(12)
            java.io.DataInputStream(temp.inputStream()).use { it.readFully(header) }
            require(String(header, 0, 4, Charsets.US_ASCII) == "RIFF" &&
                String(header, 8, 4, Charsets.US_ASCII) == "sfbk") { "Invalid SF2 header" }
            validate(temp)
            if(cancelled())throw java.util.concurrent.CancellationException()
            val reservedName = if (ReservedSoundFonts.isReservedDigest(actual) && !SoundFontPresets.isReservedName(requested.name)) "sscanindia-" + requested.name else requested.name
            val target = File(directory,reservedName)
            check(!exists(target.name)) { "Sound pack already exists" }
            if (SoundFontPresets.isReservedName(target.name)) ReservedSoundFonts(context).rememberNamed(target.name,actual)
            java.nio.file.Files.move(temp.toPath(),target.toPath())
            return target
        } finally { temp.delete() }
    }
    companion object {
        const val MAX_BYTES = 1_500_000_000L
        internal fun requireImportSize(bytes:Long?) {
            require(bytes==null || bytes<0 || bytes<=MAX_BYTES) { "SoundFont exceeds the 1.5 GB limit" }
        }
    }
}

