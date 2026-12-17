package com.musicstudiopro.portable
import java.io.File
import java.net.URL
import java.net.URLDecoder
import java.io.ByteArrayOutputStream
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
    private var meta:JSONObject?=null
    private var buffer=ByteArrayOutputStream()
    private fun response(code:Int,body:JSONObject=JSONObject(),headers:Map<String,String> = emptyMap())=ProjectDriveStorage.Response(code,headers,body.toString().toByteArray())
    private fun add(o:JSONObject,b:ByteArray?):JSONObject{
        val id="id"+(rows.size+1)
        o.put("id",id).put("ownedByMe",true).put("shared",false).put("trashed",false)
        if(b!=null){o.put("size",b.size.toString()).put("sha256Checksum",ProjectDriveStorage.sha(b));blobs[id]=b;commits.add(o.getJSONObject("appProperties").getString("msp_kind"))}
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
            return response(200,JSONObject().put("files",JSONArray(result)))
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
            return response(200,add(meta!!,buffer.toByteArray()))
        }
        if(method=="GET" && query["alt"]=="media"){
            val b=blobs.getValue(u.path.substringAfterLast('/'))
            val r=Regex("bytes=(\\d+)-(\\d+)").matchEntire(headers.getValue("Range"))!!
            val start=r.groupValues[1].toInt();val end=r.groupValues[2].toInt();val data=b.copyOfRange(start,end+1)
            if(tamper)data[0]=(data[0].toInt() xor 1).toByte()
            return ProjectDriveStorage.Response(206,mapOf("Content-Range" to "bytes $start-$end/"+b.size),data)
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
    val owner=File(workspace,"cloud-owner-kotlin");check(owner.mkdir())
    ProjectCloudOwner.bind(owner,session.subject);ProjectCloudOwner.bind(owner,session.subject)
    reject{ProjectCloudOwner.bind(owner,"different-account")}
    check(File(owner,"cloud-owner").readText()==session.subject)
    val uploads=fake.uploads;check(drive.publish(snapshot)==r && fake.uploads==uploads)
    val dest=File(workspace,"drive-kotlin-download");drive.fetch(r.projectId,r.revisionId,dest)
    check(File(dest,"manifest.json").readBytes().contentEquals(File(snapshot,"manifest.json").readBytes()))
    fake.tamper=true;reject{drive.catalog()};val broken=File(workspace,"drive-kotlin-corrupt");reject{drive.fetch(r.projectId,r.revisionId,broken)};check(!broken.exists());fake.tamper=false
    reject{drive.fetch(r.projectId,r.revisionId,dest)}
    val root=fake.rows.values.first();root.put("shared",true);reject{drive.revisions()};root.put("shared",false)
    reject{ProjectDriveStorage(session,FakeDrive().apply{untrusted=true}).publish(snapshot)}
    reject{ProjectDriveStorage(session,FakeDrive(),{true}).publish(snapshot)}
    val b=FakeDrive().apply{badAck=true};reject{ProjectDriveStorage(session,b).publish(snapshot)};check(b.commits.none{it=="revision-v1"})
    println("ANDROID_MANUAL_CLOUD_POLICY PASS; verified catalog and account isolation")
    println("ANDROID_PRIVATE_DRIVE_STORAGE PASS; account, quota, chunk acknowledgement, immutable reuse, manifest-last, integrity, no overwrite")
}
