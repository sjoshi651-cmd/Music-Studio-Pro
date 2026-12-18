package com.musicstudiopro

import android.content.ContextWrapper
import android.net.Uri
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.musicstudiopro.portable.PortableProjectArchive
import com.musicstudiopro.portable.PortableProjectManifest
import com.musicstudiopro.portable.ProjectDriveStorage
import com.musicstudiopro.portable.ProjectGoogleSession
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import java.net.URL
import java.net.URLDecoder
import java.util.UUID

@RunWith(AndroidJUnit4::class)
class PortableProjectStoreRuntimeTest {
    /** No live Google access: serve only the exact verified snapshot bytes. */
    private class ReadOnlyDrive(snapshot:File,manifest:PortableProjectManifest):ProjectDriveStorage.Transport {
        private val root="fixture-root"
        private val rows=linkedMapOf<String,JSONObject>()
        private val files=linkedMapOf<String,ByteArray>()
        init {
            fun add(name:String,kind:String,data:ByteArray?){
                val id=if(data==null)root else "fixture-"+rows.size
                val row=JSONObject().put("id",id).put("name",name)
                    .put("mimeType",if(data==null)ProjectDriveStorage.FOLDER else "application/octet-stream")
                    .put("ownedByMe",true).put("shared",false).put("trashed",false)
                    .put("appProperties",JSONObject().put("msp_kind",kind))
                if(data!=null){
                    row.put("parents",JSONArray(listOf(root))).put("size",data.size.toString())
                        .put("sha256Checksum",ProjectDriveStorage.sha(data))
                    files[id]=data
                }
                rows[id]=row
            }
            add(ProjectDriveStorage.ROOT,"root-v1",null)
            add(ProjectDriveStorage.rev(manifest.projectId,manifest.revisionId),"revision-v1",File(snapshot,"manifest.json").readBytes())
            for(hash in manifest.assets.keys)add("blob-$hash","blob-v1",File(snapshot,PortableProjectManifest.assetRelativePath(hash)).readBytes())
        }
        override fun request(method:String,url:String,token:String,headers:Map<String,String>,body:ByteArray?):ProjectDriveStorage.Response {
            check(method=="GET" && token=="fixture-token")
            val u=URL(url)
            val query=u.query.orEmpty().split('&').filter{it.contains('=')}.associate{it.substringBefore('=') to URLDecoder.decode(it.substringAfter('='),"UTF-8")}
            fun json(o:JSONObject)=ProjectDriveStorage.Response(200,emptyMap(),o.toString().toByteArray())
            if(u.path.endsWith("/about"))return json(JSONObject().put("user",JSONObject().put("emailAddress","fixture@example.com")).put("storageQuota",JSONObject().put("usage","0")))
            if(u.path=="/drive/v3/files"){
                val q=query.getValue("q")
                val kind=Regex("value='([^']+)'").find(q)!!.groupValues[1]
                val name=Regex("name = '([^']+)'").find(q)?.groupValues?.get(1)
                val parent=Regex("'([^']+)' in parents").find(q)?.groupValues?.get(1)
                val listed=rows.values.filter{it.getJSONObject("appProperties").getString("msp_kind")==kind && (name==null || it.getString("name")==name) && (parent==null || it.optJSONArray("parents")?.optString(0)==parent)}
                    .map{JSONObject(it.toString()).apply{if(has("parents"))remove("parents")}}
                return json(JSONObject().put("files",JSONArray(listed)))
            }
            val id=u.path.substringAfterLast('/')
            if(query["alt"]=="media"){
                val bytes=files.getValue(id)
                val range=Regex("bytes=(\\d+)-(\\d+)").matchEntire(headers.getValue("Range"))!!
                val start=range.groupValues[1].toInt();val end=range.groupValues[2].toInt()
                return ProjectDriveStorage.Response(206,mapOf("Content-Range" to "bytes $start-$end/"+bytes.size),bytes.copyOfRange(start,end+1))
            }
            return json(rows.getValue(id))
        }
    }
    @Test fun originalAudioArchiveRoundTripAndConflictProtection() {
        val target=InstrumentationRegistry.getInstrumentation().targetContext
        val root=File(target.cacheDir,"portable-store-"+UUID.randomUUID()).canonicalFile
        check(root.mkdirs())
        try {
            fun store(name:String):ProjectStore {
                val dir=File(root,name);check(dir.mkdir())
                return ProjectStore(object:ContextWrapper(target){override fun getFilesDir():File=dir})
            }
            val a=store("source")
            val b=store("destination")
            val frames=44100
            val wave=ByteBuffer.allocate(44+frames*4).order(ByteOrder.LITTLE_ENDIAN)
            fun label(s:String){wave.put(s.toByteArray(Charsets.US_ASCII))}
            label("RIFF");wave.putInt(36+frames*4);label("WAVE");label("fmt ")
            wave.putInt(16);wave.putShort(1.toShort());wave.putShort(2.toShort())
            wave.putInt(44100);wave.putInt(176400);wave.putShort(4.toShort());wave.putShort(16.toShort())
            label("data");wave.putInt(frames*4)
            repeat(frames*2){wave.putShort(500.toShort())}
            val bytes=wave.array()
            val audio=File(root,"original.wav").apply{writeBytes(bytes)}
            val state=JSONObject().put("sourceName","original.wav").put("bpm",120).put("key","C major")
            for(k in listOf("hits","choices","midi","models","instruments","playbackSelection","midiSelection","included","midiGroup"))state.put(k,JSONArray())
            val saved=a.save(null,"Portable runtime fixture",Uri.fromFile(audio),state){false}
            val snapshot=File(root,"snapshot")
            val staged=a.stagePortable(saved.id,snapshot)
            staged.verifyAssets(snapshot)
            val archive=File(root,"project.msproject")
            PortableProjectArchive.write(snapshot,archive)
            val restored=File(root,"restored")
            PortableProjectArchive.read(archive,restored)
            val loaded=b.importPortable(restored,cloudOwner="fixture-account")
            assertEquals(saved.id,loaded.id)
            assertArrayEquals(bytes,loaded.audio.readBytes())
            assertEquals("Portable runtime fixture",loaded.state.getString("name"))
            assertEquals("original.wav",loaded.state.getString("sourceName"))
            assertEquals("fixture-account",File(loaded.audio.parentFile,"cloud-owner").readText())
            assertTrue(runCatching{b.importPortable(restored)}.isFailure)
            assertEquals(1,b.list().size)
            assertArrayEquals(bytes,b.load(saved.id).audio.readBytes())
            assertArrayEquals(bytes,a.load(saved.id).audio.readBytes())
            // Use a real Android directory alias, verified cloud data, then
            // materialize and decode the original WAV through ProjectStore.
            val cache=File(root,"restore-real-cache");check(cache.mkdir())
            val alias=File(root,"restore-cache-alias")
            Files.createSymbolicLink(alias.toPath(),cache.toPath())
            try {
                val session=ProjectGoogleSession.validateIdentity(JSONObject().put("sub","fixture-account").put("email","fixture@example.com").put("email_verified",true),"fixture@example.com","fixture-token",listOf(ProjectGoogleSession.DRIVE_SCOPE))
                val cloud=ProjectDriveStorage(session,ReadOnlyDrive(snapshot,staged))
                val revision=cloud.catalog().single()
                assertTrue(revision.requiredPresets.isEmpty())
                assertEquals(bytes.size.toLong(),revision.downloadBytes ?: -1L)
                val destination=File(alias,"cloud-restored")
                assertNotEquals(destination.absoluteFile,destination.canonicalFile)
                cloud.fetch(revision.projectId,revision.revisionId,destination)
                val restoredStore=store("cloud-destination")
                val cloudLoaded=restoredStore.importPortable(destination,cloudOwner=session.subject)
                assertEquals(saved.id,cloudLoaded.id)
                assertArrayEquals(bytes,cloudLoaded.audio.readBytes())
                assertEquals("fixture-account",File(cloudLoaded.audio.parentFile,"cloud-owner").readText())
                assertTrue(runCatching{restoredStore.importPortable(destination)}.isFailure)
                assertEquals(1,restoredStore.list().size)
            } finally { Files.deleteIfExists(alias.toPath()) }
            // Missing selectable SF2 -> exact private blob -> verified installed
            // presets -> actual project import. Wrong bytes and wrong presets
            // never create an installed SoundFont.
            val packed=File(root,"font-snapshot");check(packed.mkdir())
            val packedBlobs=File(packed,"blobs");check(packedBlobs.mkdir())
            File(snapshot,"blobs").listFiles()!!.forEach{it.copyTo(File(packedBlobs,it.name))}
            // Small parser fixture (preset headers only; no synthesis is requested).
            val bank=ByteBuffer.allocate(12+8+4+8+76).order(ByteOrder.LITTLE_ENDIAN)
            fun tag(t:String){bank.put(t.toByteArray(Charsets.US_ASCII))}
            fun phdr(n:String,program:Int,b:Int){
                bank.put(n.toByteArray(Charsets.US_ASCII).copyOf(20))
                bank.putShort(program.toShort());bank.putShort(b.toShort());bank.put(ByteArray(14))
            }
            tag("RIFF");bank.putInt(bank.capacity()-8);tag("sfbk")
            tag("LIST");bank.putInt(4+8+76);tag("pdta");tag("phdr");bank.putInt(76)
            phdr("Fixture piano",12,5);phdr("EOP",0,0)
            val bankBytes=bank.array();val digest=ProjectDriveStorage.sha(bankBytes)
            File(packed,PortableProjectManifest.assetRelativePath(digest)).writeBytes(bankBytes)
            val pm=JSONObject(File(snapshot,"manifest.json").readText())
            pm.getJSONObject("assets").put(digest,bankBytes.size)
            pm.put("lastPreset",JSONObject().put("font",digest).put("name","Fixture piano").put("bank",5).put("program",12))
            File(packed,"manifest.json").writeText(pm.toString())
            val m=PortableProjectManifest.decode(File(packed,"manifest.json").readBytes())
            m.verifyAssets(packed)
            val fontRoot=File(root,"font-projects");check(fontRoot.mkdir())
            val fontContext=object:ContextWrapper(target){override fun getFilesDir():File=fontRoot}
            val session=ProjectGoogleSession.validateIdentity(JSONObject().put("sub","fixture-account").put("email","fixture@example.com").put("email_verified",true),"fixture@example.com","fixture-token",listOf(ProjectGoogleSession.DRIVE_SCOPE))
            val fontCloud=ProjectDriveStorage(session,ReadOnlyDrive(packed,m))
            val row=fontCloud.catalog().single()
            val readiness=CloudRestoreRequirements.inspect(fontContext,row)
            assertFalse(readiness.canRestore);assertTrue(readiness.fonts.single().downloadable)
            val download=fontCloud.fetchRequiredSoundFont(row.projectId,row.revisionId,digest,File(root,"downloaded-font.sf2"))
            assertArrayEquals(bankBytes,download.readBytes())
            val manager=com.musicstudiopro.soundpacks.SoundPackManager(fontContext)
            val before=manager.installed().size
            assertTrue(runCatching{bankBytes.copyOf().apply{this[lastIndex]=1}.inputStream().use{manager.installRestoreSoundFont(it,digest,bankBytes.size.toLong(),setOf(5 to 12))}}.isFailure)
            assertTrue(runCatching{download.inputStream().use{manager.installRestoreSoundFont(it,digest,bankBytes.size.toLong(),setOf(5 to 13))}}.isFailure)
            assertEquals(before,manager.installed().size)
            assertTrue(runCatching{download.inputStream().use{manager.installRestoreSoundFont(it,digest,bankBytes.size.toLong(),setOf(5 to 12)){true}}}.isFailure)
            assertEquals(before,manager.installed().size)
            download.inputStream().use{manager.installRestoreSoundFont(it,digest,bankBytes.size.toLong(),setOf(5 to 12))}
            val checked=CloudRestoreRequirements.inspect(fontContext,row)
            assertTrue(checked.fonts.single().ready);assertTrue(checked.canRestore)
            val fontSnapshot=File(root,"with-font-cloud-restore")
            fontCloud.fetch(row.projectId,row.revisionId,fontSnapshot)
            val completed=ProjectStore(fontContext).importPortable(fontSnapshot,cloudOwner=session.subject)
            assertEquals(saved.id,completed.id);assertArrayEquals(bytes,completed.audio.readBytes())
            assertFalse(CloudRestoreRequirements.inspect(fontContext,row).localAvailable)
            val c=store("cancelled")
            assertTrue(runCatching{c.importPortable(restored,cancelled={true})}.isFailure)
            assertTrue(c.list().isEmpty())
            assertArrayEquals(bytes,a.load(saved.id).audio.readBytes())
        }finally{root.deleteRecursively()}
    }
}
