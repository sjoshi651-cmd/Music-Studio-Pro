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
            val readiness=CloudRestoreRequirements.inspect(fontContext,row,session.subject)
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
            val checked=CloudRestoreRequirements.inspect(fontContext,row,session.subject)
            assertTrue(checked.fonts.single().ready);assertTrue(checked.canRestore)
            val fontSnapshot=File(root,"with-font-cloud-restore")
            fontCloud.fetch(row.projectId,row.revisionId,fontSnapshot)
            val completed=ProjectStore(fontContext).importPortable(fontSnapshot,cloudOwner=session.subject)
            assertEquals(saved.id,completed.id);assertArrayEquals(bytes,completed.audio.readBytes())
            assertEquals(completed.id,CloudRestoreRequirements.inspect(fontContext,row,session.subject).exactLocalId)
            val c=store("cancelled")
            assertTrue(runCatching{c.importPortable(restored,cancelled={true})}.isFailure)
            assertTrue(c.list().isEmpty())
            assertArrayEquals(bytes,a.load(saved.id).audio.readBytes())
        }finally{root.deleteRecursively()}
    }
    @Test fun cloudRevisionsOpenIndependentlyAndPreserveOlderCopies() {
        val target=InstrumentationRegistry.getInstrumentation().targetContext
        val root=File(target.cacheDir,"revision-store-"+UUID.randomUUID()).canonicalFile
        check(root.mkdirs())
        try {
            fun context(name:String):ContextWrapper {
                val dir=File(root,name);check(dir.mkdir())
                return object:ContextWrapper(target){override fun getFilesDir():File=dir}
            }
            val sourceContext=context("source")
            val source=ProjectStore(sourceContext)
            val destContext=context("destination")
            val dest=ProjectStore(destContext)
            val legacy=ProjectStore(context("legacy"))
            val frames=44100
            fun wave(file:File,sample:Int):File{
                val b=ByteBuffer.allocate(44+frames*4).order(ByteOrder.LITTLE_ENDIAN)
                fun label(v:String){b.put(v.toByteArray(Charsets.US_ASCII))}
                label("RIFF");b.putInt(36+frames*4);label("WAVE");label("fmt ")
                b.putInt(16);b.putShort(1.toShort());b.putShort(2.toShort())
                b.putInt(44100);b.putInt(176400);b.putShort(4.toShort());b.putShort(16.toShort())
                label("data");b.putInt(frames*4);repeat(frames*2){b.putShort(sample.toShort())}
                return file.apply{writeBytes(b.array())}
            }
            val audio=wave(File(root,"original.wav"),100)
            val names=listOf("bass","drums","guitar","other","piano","vocals")
            fun state(version:Int,bpm:Double):JSONObject{
                val stemDir=File(sourceContext.filesDir,"stems/v$version");check(stemDir.mkdirs())
                val midiDir=File(sourceContext.filesDir,"midi/v$version");check(midiDir.mkdirs())
                val stems=names.mapIndexed{i,n->n to wave(File(stemDir,"$n.wav"),version*1000+i)}.toMap()
                val midi=File(midiDir,"piano.mid").also{MidiWriter.write(emptyList(),it,bpm,"C major")}
                val o=JSONObject().put("frames",frames.toLong()).put("base",source.encode(stems))
                    .put("other",JSONArray()).put("drums",JSONArray()).put("active",source.encode(stems))
                return JSONObject().put("sourceName","original.wav").put("bpm",bpm).put("key","C major")
                    .put("inspection","Fixture inspection").put("mixVolumes",JSONObject().put("piano",if(version==1)175 else 45).put("bass",if(version==1)0 else 200).put("vocals",if(version==1)100.0 else 398.1072))
                    .put("output",o).put("midi",source.encode(mapOf("piano" to midi))).apply{
                        for(k in listOf("hits","choices","models","instruments","playbackSelection","midiSelection","midiGroup"))put(k,JSONArray())
                        put("included",JSONArray(if(version==1)names else listOf("bass","piano")))
                    }
            }
            val session=ProjectGoogleSession.validateIdentity(JSONObject().put("sub","fixture-account").put("email","fixture@example.com").put("email_verified",true),"fixture@example.com","fixture-token",listOf(ProjectGoogleSession.DRIVE_SCOPE))
            val subject=session.subject
            val first=source.save(null,"Same title",Uri.fromFile(audio),state(1,101.0)){false}
            source.bindCloudOwner(first.id,subject)
            val one=File(root,"one");val m1=source.stagePortable(first.id,one)
            val row1=ProjectDriveStorage(session,ReadOnlyDrive(one,m1)).catalog().single()
            assertNotNull(row1.manifestSha256)
            val token=source.savedStateToken(first.id)
            assertFalse(source.recordCloudBackup(first.id,subject,m1,"stale-token"))
            assertTrue(source.recordCloudBackup(first.id,subject,m1,token))
            assertEquals(first.id,source.exactLocalRevision(subject,row1))

            // Editing an exact snapshot creates a working copy with the same
            // logical cloud project ID and different local project ID.
            val updated=source.save(first.id,"Same title",Uri.fromFile(first.audio),state(2,114.0)){false}
            assertNotEquals(first.id,updated.id)
            assertEquals(101.0,source.load(first.id).state.getDouble("bpm"),0.0)
            assertEquals(114.0,source.load(updated.id).state.getDouble("bpm"),0.0)
            assertEquals(subject,File(updated.audio.parentFile,"cloud-owner").readText())
            val two=File(root,"two");val staged2=source.stagePortable(updated.id,two)
            assertEquals(m1.projectId,staged2.projectId)
            // Same display name, timestamp and short revision prefix. Full IDs
            // and verified manifest hashes must still distinguish the two.
            val modified=JSONObject(staged2.json).put("modifiedMs",row1.modifiedMs)
            val distinct=UUID.randomUUID().toString().replaceRange(0,8,m1.revisionId.take(8))
            modified.put("revisionId",distinct)
            File(two,"manifest.json").writeText(modified.toString())
            val m2=PortableProjectManifest.decode(File(two,"manifest.json").readBytes())
            val row2=ProjectDriveStorage(session,ReadOnlyDrive(two,m2)).catalog().single()
            assertEquals(row1.name,row2.name);assertEquals(row1.modifiedMs,row2.modifiedMs)
            assertEquals(row1.revisionId.take(8),row2.revisionId.take(8))
            assertNotEquals(row1.revisionId,row2.revisionId)

            // Existing unproven local copy must not block or masquerade as
            // either cloud revision. An old verified import can be recognized.
            val old=dest.importPortable(one)
            val oldState=dest.load(old.id).state.toString()
            assertEquals(first.id,old.id)
            assertNull(dest.exactLocalRevision(subject,row1))
            assertNull(dest.exactLocalRevision(subject,row2))
            val prior=legacy.importPortable(one,cloudOwner=subject)
            assertEquals(prior.id,legacy.exactLocalRevision(subject,row1))
            assertNull(legacy.exactLocalRevision(subject,row2))

            val before=dest.list().size
            assertTrue(runCatching{dest.importCloudRevision(two,row1,subject)}.isFailure)
            assertTrue(runCatching{dest.importCloudRevision(two,row2,subject){true}}.isFailure)
            assertEquals(before,dest.list().size)
            assertTrue(CloudRestoreRequirements.inspect(destContext,row1,subject).canRestore)
            val a=dest.importCloudRevision(one,row1,subject)
            assertNotEquals(old.id,a.id)
            assertEquals(a.id,dest.exactLocalRevision(subject,row1))
            assertEquals(a.id,CloudRestoreRequirements.inspect(destContext,row1,subject).exactLocalId)
            assertTrue(CloudRestoreRequirements.inspect(destContext,row2,subject).canRestore)
            val b=dest.importCloudRevision(two,row2,subject)
            assertNotEquals(a.id,b.id)
            assertEquals(a.id,dest.importCloudRevision(one,row1,subject).id)
            assertEquals(b.id,dest.importCloudRevision(two,row2,subject).id)
            assertEquals(3,dest.list().size)
            assertEquals(oldState,dest.load(old.id).state.toString())
            assertEquals(a.id,dest.exactLocalRevision(subject,row1))
            assertEquals(b.id,dest.exactLocalRevision(subject,row2))
            assertNull(dest.exactLocalRevision("different-account",row1))
            assertNull(dest.exactLocalRevision(subject,row1.copy(manifestSha256="0".repeat(64))))
            assertEquals(setOf(row1.revisionId,row2.revisionId),dest.list().mapNotNull{it.revisionId}.toSet())
            val aState=dest.load(a.id).state;val bState=dest.load(b.id).state
            assertEquals(101.0,aState.getDouble("bpm"),0.0)
            assertEquals(175,aState.getJSONObject("mixVolumes").getInt("piano"))
            assertEquals(0,aState.getJSONObject("mixVolumes").getInt("bass"))
            assertEquals(45,bState.getJSONObject("mixVolumes").getInt("piano"))
            assertEquals(200,bState.getJSONObject("mixVolumes").getInt("bass"))
            assertEquals(398.1072,bState.getJSONObject("mixVolumes").getDouble("vocals"),0.000001)
            assertEquals(3_981_072,
                com.musicstudiopro.portable.MixVolumeState.decode(bState.getJSONObject("mixVolumes"),names.toSet()).getValue("vocals"))
            assertFalse(aState.getJSONObject("mixVolumes").has("vocals"))
            assertEquals("Fixture inspection",aState.optString("inspection"))
            assertEquals("Fixture inspection",bState.optString("inspection"))
            assertEquals(114.0,bState.getDouble("bpm"),0.0)
            assertEquals(6,aState.getJSONArray("included").length())
            assertEquals(2,bState.getJSONArray("included").length())
            val aStem=dest.decode(aState.getJSONObject("output").getJSONArray("active"),"stems").getValue("piano")
            val bStem=dest.decode(bState.getJSONObject("output").getJSONArray("active"),"stems").getValue("piano")
            assertNotEquals(aStem.canonicalPath,bStem.canonicalPath)
            assertFalse(aStem.readBytes().contentEquals(bStem.readBytes()))
            val aMidi=dest.decode(aState.getJSONArray("midi"),"midi").getValue("piano")
            val bMidi=dest.decode(bState.getJSONArray("midi"),"midi").getValue("piano")
            assertNotEquals(aMidi.canonicalPath,bMidi.canonicalPath)
            assertFalse(aMidi.readBytes().contentEquals(bMidi.readBytes()))
            assertArrayEquals(audio.readBytes(),a.audio.readBytes())
            assertArrayEquals(audio.readBytes(),b.audio.readBytes())

            // Editing a restored revision, then backing it up, does not change
            // the original revision, provenance, or shared project lineage.
            val edited=dest.save(b.id,"Edited",Uri.fromFile(b.audio),JSONObject(bState.toString()).put("bpm",130.0)){false}
            assertNotEquals(b.id,edited.id)
            assertEquals(114.0,dest.load(b.id).state.getDouble("bpm"),0.0)
            assertEquals(130.0,dest.load(edited.id).state.getDouble("bpm"),0.0)
            assertEquals(b.id,dest.exactLocalRevision(subject,row2))
            val reexport=dest.stagePortable(edited.id,File(root,"edited-export"))
            assertEquals(m1.projectId,reexport.projectId)
            // A lost local asset must not continue to be advertised as exact.
            check(bStem.delete())
            assertNull(dest.exactLocalRevision(subject,row2))
            assertEquals(a.id,dest.exactLocalRevision(subject,row1))
            assertNotEquals(b.id,dest.importCloudRevision(two,row2,subject).id)
        }finally{root.deleteRecursively()}
    }

    @Test fun localCompleteSessionSaveAndRestore() {
        val target=InstrumentationRegistry.getInstrumentation().targetContext
        val root=File(target.cacheDir,"local-session-"+UUID.randomUUID())
        check(root.mkdirs())
        try {
            val files=File(root,"files").apply{check(mkdir())}
            val cache=File(root,"cache").apply{check(mkdir())}
            val context=object:ContextWrapper(target){
                override fun getFilesDir()=files
                override fun getCacheDir()=cache
            }
            val store=ProjectStore(context)
            val frames=44100
            fun wav(name:String,sample:Short):File{
                val b=ByteBuffer.allocate(44+frames*4).order(ByteOrder.LITTLE_ENDIAN)
                fun tag(s:String){b.put(s.toByteArray(Charsets.US_ASCII))}
                tag("RIFF");b.putInt(36+frames*4);tag("WAVEfmt ");b.putInt(16)
                b.putShort(1);b.putShort(2);b.putInt(44100);b.putInt(176400)
                b.putShort(4);b.putShort(16);tag("data");b.putInt(frames*4)
                repeat(frames*2){b.putShort(sample)}
                return File(root,name+".wav").apply{writeBytes(b.array())}
            }
            val hh=wav("hh",100);val residual=wav("residual",20);val guitar=wav("guitar",200);val whole=wav("whole",300)
            val replaced=wav("replaced",400);val synth=wav("synth",500);val final=wav("final",600)
            val active=mapOf("hh" to hh,"drums_residual" to residual,"guitar" to guitar)
            val preset=com.musicstudiopro.replacement.ReplacementSession.Instrument("/fixture.sf2",0,1)
            val tracks=listOf(com.musicstudiopro.replacement.ReplacementSession.Track("hh",confirmed=true),
                com.musicstudiopro.replacement.ReplacementSession.Track("drums_residual",confirmed=true),
                com.musicstudiopro.replacement.ReplacementSession.Track("guitar",preset,previewed=true,confirmed=true))
            val plan=com.musicstudiopro.sfz.DrumHitTiming.Plan(frames.toLong(),longArrayOf(1000,5000),
                listOf(com.musicstudiopro.sfz.DrumHitTiming.Hit(0,1000,42,75,1000),
                    com.musicstudiopro.sfz.DrumHitTiming.Hit(1,5100,42,80,5000,true)))
            val state=com.musicstudiopro.replacement.LocalMixSnapshot.State(frames.toLong(),false,setOf("hh","guitar"),
                setOf("hh","guitar"),true,tracks,mapOf("hh" to com.musicstudiopro.replacement.LocalMixSnapshot.Drum(hh,replaced,"Test SFZ",true,plan)),
                mapOf("guitar" to com.musicstudiopro.replacement.LocalMixSnapshot.Preview(preset,synth,"Test SF2")),final,null)
            val gain=com.musicstudiopro.portable.VolumeFader.MAX_GAIN
            val volumeJson=com.musicstudiopro.portable.MixVolumeState.encode(mapOf("hh" to gain))
            val saved=store.save(null,"Complete local project",Uri.fromFile(whole),JSONObject().put("mixVolumes",volumeJson),state){false}
            assertEquals(gain,com.musicstudiopro.portable.MixVolumeState.decode(store.load(saved.id).state.getJSONObject("mixVolumes"),active.keys).getValue("hh"))
            val wetBytes=replaced.readBytes();val sf2Bytes=synth.readBytes();val finalBytes=final.readBytes()
            replaced.delete();synth.delete();final.delete()
            val opened=store.loadLocalMix(store.load(saved.id),frames.toLong(),active,whole,setOf("guitar")){false}!!
            assertFalse(opened.whole);assertTrue(opened.visible);assertEquals(state.group,opened.group)
            assertEquals(state.included,opened.included);assertEquals(tracks,opened.tracks)
            assertTrue(opened.drums.getValue("hh").manual)
            assertEquals(plan.hits,opened.drums.getValue("hh").plan!!.hits)
            assertArrayEquals(plan.anchors,opened.drums.getValue("hh").plan!!.anchors)
            assertArrayEquals(wetBytes,opened.drums.getValue("hh").wav.readBytes())
            assertArrayEquals(sf2Bytes,opened.previews.getValue("guitar").wav.readBytes())
            assertArrayEquals(finalBytes,opened.finalMix!!.readBytes())
            // A cancelled save leaves the previous complete snapshot intact.
            assertTrue(runCatching{store.save(saved.id,"Cancelled",Uri.fromFile(whole),JSONObject(),opened){true}}.isFailure)
            assertEquals("Complete local project",store.load(saved.id).state.getString("name"))
            opened.drums.getValue("hh").wav.delete()
            val restored=store.loadLocalMix(store.load(saved.id),frames.toLong(),active,whole,setOf("guitar")){false}!!
            assertArrayEquals(wetBytes,restored.drums.getValue("hh").wav.readBytes())
            val record=store.load(saved.id).state.getJSONObject("localMixSnapshot")
            val folder=File(File(File(files,"projects"),saved.id),record.getString("folder"))
            File(folder,"sfz-hh.wav").apply{writeBytes(readBytes().also{it[it.lastIndex]=(it.last().toInt() xor 1).toByte()})}
            assertTrue(runCatching{store.loadLocalMix(store.load(saved.id),frames.toLong(),active,whole,setOf("guitar")){false}}.isFailure)
        }finally{root.deleteRecursively()}
    }

}
