package com.musicstudiopro.portable
import java.io.File
import java.net.URL
import java.net.URLDecoder
import java.io.ByteArrayOutputStream
import java.nio.file.Files
import org.json.JSONObject
import org.json.JSONArray

private class FakeDrive:ProjectDriveStorage.Transport{
    val rows=linkedMapOf<String,JSONObject>()
    val blobs=mutableMapOf<String,ByteArray>()
    val commits=mutableListOf<String>()
    var email="fixture@example.com"
    var limit=1000000000L
    var rejectKind:String?=null
    var tamper=false
    var untrusted=false
    var badAck=false
    var uploads=0
    var metadataReads=0
    var partialAck=false
    var detectedMime=false
    var wrongSha=false
    var wrongSize=false
    var nativeObject=false
    var delayedSha=false
    var partialList=false
    var conflictingList=false
    private val seenMetadata=mutableSetOf<String>()
    private var meta:JSONObject?=null
    private var buffer=ByteArrayOutputStream()
    private fun response(code:Int,body:JSONObject=JSONObject(),headers:Map<String,String> = emptyMap())=ProjectDriveStorage.Response(code,headers,body.toString().toByteArray())
    private fun add(o:JSONObject,b:ByteArray?):JSONObject{
        val id="id"+(rows.size+1)
        o.put("id",id).put("ownedByMe",true).put("shared",false).put("trashed",false)
        if(b!=null){
            val kind=o.getJSONObject("appProperties").getString("msp_kind")
            o.put("size",(b.size+if(wrongSize)1 else 0).toString()).put("sha256Checksum",if(wrongSha)"0".repeat(64) else ProjectDriveStorage.sha(b))
            if(detectedMime)o.put("mimeType",if(kind=="revision-v1")"application/json" else "audio/wav")
            if(nativeObject)o.put("mimeType","application/vnd.google-apps.document")
            blobs[id]=b;commits.add(kind)
        }
        rows[id]=o;return o
    }
    override fun request(method:String,url:String,token:String,headers:Map<String,String>,body:ByteArray?):ProjectDriveStorage.Response{
        check(token=="fixture-token")
        val u=URL(url);val query=u.query.orEmpty().split('&').filter{it.contains('=')}.associate{it.substringBefore('=') to URLDecoder.decode(it.substringAfter('='),"UTF-8")}
        if(u.path.endsWith("/about"))return response(200,JSONObject().put("user",JSONObject().put("emailAddress",email)).put("storageQuota",JSONObject().put("limit",limit.toString()).put("usage","0")))
        if(method=="GET" && u.path=="/drive/v3/files"){
            val q=query.getValue("q")
            val kind=Regex("value='([^']+)'").find(q)!!.groupValues[1]
            val name=Regex("name = '([^']+)'").find(q)?.groupValues?.get(1)
            val parent=Regex("'([^']+)' in parents").find(q)?.groupValues?.get(1)
            val result=rows.values.filter{it.getJSONObject("appProperties").getString("msp_kind")==kind && (name==null || it.getString("name")==name) && (parent==null || it.optJSONArray("parents")?.optString(0)==parent)}
            val listed=result.map{original->
                JSONObject(original.toString()).apply {
                    if(partialList){
                        if(has("parents")){remove("parents");if(conflictingList)put("shared",true)}
                        else remove("appProperties")
                    }
                }
            }
            return response(200,JSONObject().put("files",JSONArray(listed)))
        }
        if(method=="POST" && u.path=="/drive/v3/files")return response(200,add(JSONObject(body!!.toString(Charsets.UTF_8)),null))
        if(method=="POST" && u.path=="/upload/drive/v3/files"){
            meta=JSONObject(body!!.toString(Charsets.UTF_8));buffer=ByteArrayOutputStream();uploads++
            if(meta!!.getJSONObject("appProperties").getString("msp_kind")==rejectKind)return response(503)
            return response(200,headers=mapOf("Location" to (if(untrusted)"https://evil.invalid/upload" else ProjectDriveStorage.UP+"?upload_id=fixture")))
        }
        if(method=="PUT"){
            val range=Regex("bytes (\\d+)-(\\d+)/(\\d+)").matchEntire(headers.getValue("Content-Range"))!!
            val start=range.groupValues[1].toInt();val end=range.groupValues[2].toInt();val total=range.groupValues[3].toInt()
            check(start==buffer.size() && body!!.size==end-start+1);buffer.write(body)
            if(end+1<total)return response(308,headers=mapOf("Range" to if(badAck)"bytes=0-0" else "bytes=0-$end"))
            val row=add(meta!!,buffer.toByteArray())
            return response(200,if(partialAck)JSONObject().put("id",row.getString("id")).put("sha256Checksum","0".repeat(64)) else row)
        }
        if(method=="GET" && query["alt"]=="media"){
            val b=blobs.getValue(u.path.substringAfterLast('/'))
            val r=Regex("bytes=(\\d+)-(\\d+)").matchEntire(headers.getValue("Range"))!!
            val start=r.groupValues[1].toInt();val end=r.groupValues[2].toInt();val data=b.copyOfRange(start,end+1)
            if(tamper)data[0]=(data[0].toInt() xor 1).toByte()
            return ProjectDriveStorage.Response(206,mapOf("Content-Range" to "bytes $start-$end/"+b.size),data)
        }
        if(method=="GET" && u.path.startsWith("/drive/v3/files/")){
            metadataReads++
            val fid=u.path.substringAfterLast('/');val row=JSONObject(rows.getValue(fid).toString())
            if(delayedSha && seenMetadata.add(fid))row.remove("sha256Checksum")
            return response(200,row)
        }
        error("Unexpected fake request")
    }
}
fun projectDriveTest(snapshot:File,workspace:File){
    val session=ProjectGoogleSession.validateIdentity(JSONObject().put("sub","fixture").put("email","fixture@example.com").put("email_verified",true),"fixture@example.com","fixture-token",listOf(ProjectGoogleSession.DRIVE_SCOPE))
    fun reject(f:()->Unit){check(runCatching{f()}.isFailure)}
    val fake=FakeDrive();val drive=ProjectDriveStorage(session,fake)
    check(drive.revisions().isEmpty())
    fake.email="other@example.com";reject{drive.publish(snapshot)};check(fake.rows.isEmpty());fake.email="fixture@example.com"
    fake.limit=1;reject{drive.publish(snapshot)};check(fake.commits.isEmpty());fake.limit=1000000000L
    fake.rejectKind="revision-v1";reject{drive.publish(snapshot)};check(drive.revisions().isEmpty() && fake.commits.all{it=="blob-v1"})
    fake.rejectKind=null
    val r=drive.publish(snapshot);check(fake.commits.last()=="revision-v1" && drive.revisions()==listOf(r))
    val catalog=drive.catalog();check(catalog.size==1 && catalog[0].name==JSONObject(File(snapshot,"manifest.json").readText()).getString("name") && catalog[0].revisionId==r.revisionId)
    check(catalog.single().requiredPresets.isEmpty() && catalog.single().downloadBytes==PortableProjectManifest.decode(File(snapshot,"manifest.json").readBytes()).assets.values.sum())
    // Verify that requirements shown before restore come from the actual
    // authenticated manifest, and that a missing preset identifies the name,
    // bank, program and exact content digest.
    val withPreset=File(workspace,"restore-preset-fixture");check(withPreset.mkdir())
    val presetBlobs=File(withPreset,"blobs");check(presetBlobs.mkdir())
    File(snapshot,"blobs").listFiles()!!.forEach{it.copyTo(File(presetBlobs,it.name))}
    val fontHash="e".repeat(64)
    val presetManifest=JSONObject(File(snapshot,"manifest.json").readText())
        .put("lastPreset",JSONObject().put("font",fontHash).put("name","Fixture Grand Piano.sf2").put("bank",5).put("program",12))
    File(withPreset,"manifest.json").writeText(presetManifest.toString())
    val fontDrive=ProjectDriveStorage(session,FakeDrive())
    fontDrive.publish(withPreset)
    val required=fontDrive.catalog().single().requiredPresets.single()
    check(required.name=="Fixture Grand Piano.sf2" && required.sha256==fontHash && required.bank==5 && required.program==12)
    val local=File(workspace,"missing-preset-project");check(local.mkdir())
    val localStems=File(workspace,"missing-preset-stems");check(localStems.mkdir())
    val localMidi=File(workspace,"missing-preset-midi");check(localMidi.mkdir())
    val failure=runCatching{
        AndroidPortableImport.materialize(withPreset,local,localStems,localMidi,{JSONArray()},
            {_,_,_,_,_->},{true},{_,_,_,_->error("Install the exact SoundFont before importing")},{it})
    }.exceptionOrNull()?.message.orEmpty()
    check("Fixture Grand Piano.sf2" in failure && "bank 5" in failure && "program 12" in failure && fontHash in failure)
    check(required.cloudBytes==null)
    val missingDestination=File(workspace,"font-not-in-revision.sf2")
    reject{fontDrive.fetchRequiredSoundFont(fontDrive.catalog().single().projectId,fontDrive.catalog().single().revisionId,fontHash,missingDestination)}
    check(!missingDestination.exists())
    // An exact selected font asset can be fetched without downloading the audio.
    val packed=File(workspace,"packed-restore-font");check(packed.mkdir())
    val packedBlobs=File(packed,"blobs");check(packedBlobs.mkdir())
    File(snapshot,"blobs").listFiles()!!.forEach{it.copyTo(File(packedBlobs,it.name))}
    val fontData="RIFFfixture-sfbk-preset".toByteArray()
    val packedHash=ProjectDriveStorage.sha(fontData)
    File(packed,PortableProjectManifest.assetRelativePath(packedHash)).writeBytes(fontData)
    val pm=JSONObject(presetManifest.toString())
    pm.getJSONObject("lastPreset").put("font",packedHash)
    pm.getJSONObject("assets").put(packedHash,fontData.size)
    File(packed,"manifest.json").writeText(pm.toString())
    val fontFake=FakeDrive()
    val selectedDrive=ProjectDriveStorage(session,fontFake)
    val packedRevision=selectedDrive.publish(packed)
    val entry=selectedDrive.catalog().single()
    check(entry.requiredPresets.single().cloudBytes==fontData.size.toLong())
    val selectedFont=File(workspace,"selected-font.sf2")
    val unrelated=PortableProjectManifest.decode(File(packed,"manifest.json").readBytes()).assets.keys.first{it!=packedHash}
    reject{selectedDrive.fetchRequiredSoundFont(packedRevision.projectId,packedRevision.revisionId,unrelated,selectedFont)}
    check(!selectedFont.exists())
    fontFake.tamper=true
    reject{selectedDrive.fetchRequiredSoundFont(packedRevision.projectId,packedRevision.revisionId,packedHash,selectedFont)}
    check(!selectedFont.exists());fontFake.tamper=false
    selectedDrive.fetchRequiredSoundFont(packedRevision.projectId,packedRevision.revisionId,packedHash,selectedFont)
    check(selectedFont.readBytes().contentEquals(fontData))
    reject{selectedDrive.fetchRequiredSoundFont(packedRevision.projectId,packedRevision.revisionId,packedHash,selectedFont)}
    check(selectedFont.readBytes().contentEquals(fontData))
    val badAccount=File(workspace,"wrong-account-font.sf2")
    fontFake.email="wrong@example.com"
    reject{selectedDrive.fetchRequiredSoundFont(packedRevision.projectId,packedRevision.revisionId,packedHash,badAccount)}
    check(!badAccount.exists())
    println("ANDROID_RESTORE_SELECTED_SF2 PASS; exact revision membership, cloud bytes, checksum, account, non-overwrite, reference-only rejection")
    println("ANDROID_DRIVE_RESTORE_REQUIREMENTS PASS; verified download size and exact preset, detailed missing prerequisite")
    val owner=File(workspace,"cloud-owner-kotlin");check(owner.mkdir())
    ProjectCloudOwner.bind(owner,session.subject);ProjectCloudOwner.bind(owner,session.subject)
    reject{ProjectCloudOwner.bind(owner,"different-account")}
    check(File(owner,"cloud-owner").readText()==session.subject)
    val uploads=fake.uploads;check(drive.publish(snapshot)==r && fake.uploads==uploads)
    val dest=File(workspace,"drive-kotlin-download");drive.fetch(r.projectId,r.revisionId,dest)
    check(File(dest,"manifest.json").readBytes().contentEquals(File(snapshot,"manifest.json").readBytes()))
    // /data/user/0 and /data/data may alias the same Android private folder.
    // Reproduce the old generic requirement failure without relying on a device.
    val parent=File(workspace,"real-restore-parent").canonicalFile;check(parent.mkdir())
    val alias=File(workspace,"alias-restore-parent")
    Files.createSymbolicLink(alias.toPath(),parent.toPath())
    val aliasedDestination=File(alias,"restored")
    check(aliasedDestination.absoluteFile!=aliasedDestination.canonicalFile)
    check(drive.fetch(r.projectId,r.revisionId,aliasedDestination).projectId==r.projectId)
    check(File(aliasedDestination,"manifest.json").readBytes().contentEquals(File(snapshot,"manifest.json").readBytes()))
    PortableProjectManifest.decode(File(aliasedDestination,"manifest.json").readBytes()).verifyAssets(aliasedDestination)
    reject{drive.fetch(r.projectId,r.revisionId,aliasedDestination)}
    val missing=File(parent,"missing-target")
    val dangling=File(parent,"dangling")
    Files.createSymbolicLink(dangling.toPath(),missing.toPath())
    reject{drive.fetch(r.projectId,r.revisionId,dangling)}
    check(Files.isSymbolicLink(dangling.toPath()) && !missing.exists())
    val linked=File(parent,"linked")
    Files.createSymbolicLink(linked.toPath(),aliasedDestination.canonicalFile.toPath())
    reject{drive.fetch(r.projectId,r.revisionId,linked)}
    check(File(linked,"manifest.json").readBytes().contentEquals(File(snapshot,"manifest.json").readBytes()))
    val archive=File(alias,"test.msproject")
    PortableProjectArchive.write(aliasedDestination,archive)
    val offline=File(alias,"offline-restored")
    PortableProjectArchive.read(archive,offline).verifyAssets(offline)
    check(File(offline,"manifest.json").readBytes().contentEquals(File(snapshot,"manifest.json").readBytes()))
    reject{PortableProjectArchive.read(archive,dangling)}
    reject{PortableProjectArchive.write(snapshot,archive)}
    check(fake.uploads==uploads)
    println("ANDROID_DRIVE_RESTORE_ALIAS PASS; canonical cache parent accepted, existing targets and destination links rejected, offline archive round trip")

    // Mac/Android private Drive listing metadata may be partial even when the
    // immutable object itself has complete metadata. Never relax privacy.
    fake.partialList=true
    val before=fake.metadataReads
    check(drive.catalog().single().revisionId==r.revisionId)
    val partial=File(workspace,"drive-kotlin-restore-partial")
    drive.fetch(r.projectId,r.revisionId,partial).verifyAssets(partial)
    check(fake.metadataReads>before && fake.uploads==uploads)
    fake.conflictingList=true
    val conflict=File(workspace,"drive-kotlin-restore-conflict")
    reject{drive.fetch(r.projectId,r.revisionId,conflict)}
    check(!conflict.exists())
    fake.conflictingList=false;fake.partialList=false
    println("ANDROID_DRIVE_RESTORE_PARTIAL_LIST PASS; exact metadata refresh, conflicting privacy rejected")
    fake.tamper=true;reject{drive.catalog()};val broken=File(workspace,"drive-kotlin-corrupt");reject{drive.fetch(r.projectId,r.revisionId,broken)};check(!broken.exists());fake.tamper=false
    reject{drive.fetch(r.projectId,r.revisionId,dest)}
    val root=fake.rows.values.first();root.put("shared",true);reject{drive.revisions()};root.put("shared",false)
    reject{ProjectDriveStorage(session,FakeDrive().apply{untrusted=true}).publish(snapshot)}
    reject{ProjectDriveStorage(session,FakeDrive(),{true}).publish(snapshot)}
    val b=FakeDrive().apply{badAck=true};reject{ProjectDriveStorage(session,b).publish(snapshot)};check(b.commits.none{it=="revision-v1"})
    val classified=FakeDrive().apply{partialAck=true;detectedMime=true;delayedSha=true}
    val corrected=ProjectDriveStorage(session,classified)
    val cr=corrected.publish(snapshot);check(classified.metadataReads>=classified.commits.size*2)
    check(corrected.catalog().single().revisionId==cr.revisionId)
    corrected.fetch(cr.projectId,cr.revisionId,File(workspace,"drive-kotlin-classified"))
    for(bad in listOf(FakeDrive().apply{wrongSha=true},FakeDrive().apply{wrongSize=true},FakeDrive().apply{nativeObject=true})){
        reject{ProjectDriveStorage(session,bad).publish(snapshot)}
        check(bad.commits.none{it=="revision-v1"})
    }
    println("ANDROID_DRIVE_FRESH_METADATA PASS; partial completion, delayed SHA, MIME classification, strict hash/size/native-type rejection")
    println("ANDROID_MANUAL_CLOUD_POLICY PASS; verified catalog and account isolation")
    println("ANDROID_PRIVATE_DRIVE_STORAGE PASS; account, quota, chunk acknowledgement, immutable reuse, manifest-last, integrity, no overwrite")
}
