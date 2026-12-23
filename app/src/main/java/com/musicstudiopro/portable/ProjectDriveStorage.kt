package com.musicstudiopro.portable
import org.json.JSONObject
import org.json.JSONArray
import java.io.File
import java.io.RandomAccessFile
import java.io.FileOutputStream
import java.net.URL
import java.net.URLEncoder
import java.nio.file.Files
import java.security.MessageDigest
import javax.net.ssl.HttpsURLConnection

/** Immutable Drive blobs and revision manifests. Never overwrites, shares or deletes. */
internal class ProjectDriveStorage(private val session:ProjectGoogleSession,private val http:Transport=Https(),private val cancelled:()->Boolean={false}){
    data class Response(val code:Int,val headers:Map<String,String>,val data:ByteArray){
        fun header(k:String)=headers.entries.firstOrNull{it.key.equals(k,true)}?.value
        fun json()=JSONObject(data.toString(Charsets.UTF_8))
    }
    interface Transport{fun request(method:String,url:String,token:String,headers:Map<String,String>,body:ByteArray?):Response}
    class Https:Transport{
        override fun request(method:String,url:String,token:String,headers:Map<String,String>,body:ByteArray?):Response{
            val u=URL(url)
            require(u.protocol=="https" && u.host=="www.googleapis.com" && u.userInfo==null && u.ref==null && u.port in listOf(-1,443) && (u.path.startsWith("/drive/v3/") || u.path=="/upload/drive/v3/files")){"Untrusted Drive endpoint"}
            val c=u.openConnection() as HttpsURLConnection
            try{
                c.requestMethod=method;c.instanceFollowRedirects=false;c.connectTimeout=20000;c.readTimeout=60000
                c.setRequestProperty("Authorization","Bearer "+token);c.setRequestProperty("Accept-Encoding","identity")
                headers.forEach{(k,v)->c.setRequestProperty(k,v)}
                if(body!=null){c.doOutput=true;c.setFixedLengthStreamingMode(body.size);c.outputStream.use{it.write(body)}}
                val code=c.responseCode
                val bytes=if(code in 200..299)c.inputStream.use{input->
                    val out=java.io.ByteArrayOutputStream();val b=ByteArray(65536)
                    while(true){val n=input.read(b);if(n<0)break;require(out.size()+n<=CHUNK+1048576){"Drive response exceeds the expected download size"};out.write(b,0,n)}
                    out.toByteArray()
                }else ByteArray(0)
                return Response(code,c.headerFields.filterKeys{it!=null}.mapKeys{it.key!!}.mapValues{it.value.firstOrNull().orEmpty()},bytes)
            }finally{c.disconnect()}
        }
    }
    companion object{
        const val API="https://www.googleapis.com/drive/v3/"
        const val UP="https://www.googleapis.com/upload/drive/v3/files"
        const val ROOT="Music Studio Pro Projects v1"
        const val FOLDER="application/vnd.google-apps.folder"
        const val FIELDS="id,name,mimeType,parents,ownedByMe,shared,trashed,size,sha256Checksum,appProperties"
        const val CHUNK=4194304
        const val LIMIT=68719476736L
        fun sha(b:ByteArray)=hex(MessageDigest.getInstance("SHA-256").digest(b))
        fun hex(b:ByteArray)=b.joinToString(""){"%02x".format(it.toInt() and 255)}
        fun q(vararg p:Pair<String,String>)=p.joinToString("&"){URLEncoder.encode(it.first,"UTF-8")+"="+URLEncoder.encode(it.second,"UTF-8")}
        fun id(s:String)=s.also{require(it.matches(Regex("[A-Za-z0-9_-]{1,200}")))}
        fun uuid(s:String)=s.also{require(it.matches(Regex("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}")))}
        fun digest(s:String)=s.also{require(it.matches(Regex("[0-9a-f]{64}")))}
        fun prop(kind:String)="appProperties has { key='msp_kind' and value='$kind' }"
        fun rev(p:String,r:String)=uuid(p)+"_"+uuid(r)+".json"
    }
    data class Quota(val limit:Long?,val usage:Long)
    data class Revision(val projectId:String,val revisionId:String)
    data class RequiredPreset(val name:String,val sha256:String,val bank:Int,val program:Int,val cloudBytes:Long?=null)
    data class CatalogEntry(val projectId:String,val revisionId:String,val name:String,val modifiedMs:Long,
        val downloadBytes:Long?=null,val requiredPresets:List<RequiredPreset> = emptyList(),
        val manifestSha256:String?=null)
    private fun requiredPresets(manifest:JSONObject):List<RequiredPreset>{
        val presets=linkedMapOf<String,RequiredPreset>()
        fun add(p:JSONObject?){
            if(p==null)return
            val sha=p.getString("font");val bank=p.getInt("bank");val program=p.getInt("program")
            val name=p.getString("name").ifBlank{"SoundFont "+sha.take(12)}
            presets.putIfAbsent("$sha:$bank:$program",RequiredPreset(name,sha,bank,program))
        }
        add(manifest.optJSONObject("lastPreset"))
        val tracks=manifest.getJSONObject("tracks")
        for(key in tracks.keys()){
            val t=tracks.getJSONObject(key)
            add(t.getJSONObject("replacement").optJSONObject("preset"))
            val ranked=t.getJSONObject("history").getJSONArray("ranked")
            for(i in 0 until ranked.length())add(ranked.getJSONObject(i))
        }
        return presets.values.sortedWith(compareBy({it.name.lowercase(java.util.Locale.ROOT)},{it.sha256},{it.bank},{it.program}))
    }
    private fun checkCancel(){if(cancelled())throw java.util.concurrent.CancellationException()}
    private fun call(method:String,url:String,h:Map<String,String> = emptyMap(),b:ByteArray?=null):Response{
        checkCancel();val r=http.request(method,url,session.accessToken(),h,b)
        require(r.code!=401){"Google session expired; reconnect"}
        require(r.code!=403){"Google Drive permission or quota denied"}
        require(r.code!=429 && r.code !in 500..599){"Drive temporarily unavailable; retry"}
        return r
    }
    private fun json(method:String,url:String,obj:JSONObject?=null):JSONObject{
        val r=call(method,url,if(obj==null)emptyMap() else mapOf("Content-Type" to "application/json"),obj?.toString()?.toByteArray())
        require(r.code in 200..299){"Drive request failed"};return r.json()
    }
    fun quota():Quota{
        val a=json("GET",API+"about?"+q("fields" to "user(emailAddress),storageQuota(limit,usage)"))
        require(a.getJSONObject("user").getString("emailAddress").equals(session.email,true)){"Drive account mismatch"}
        val v=a.getJSONObject("storageQuota")
        return Quota(v.optString("limit").takeIf{it.isNotEmpty()}?.toLong(),v.getString("usage").toLong()).also{require(it.usage>=0 && (it.limit==null || it.limit>=0))}
    }
    private fun list(filter:String):List<JSONObject>{
        val result=mutableListOf<JSONObject>();val seen=mutableSetOf<String>();var page=""
        do{
            val params=mutableListOf("q" to "trashed = false and $filter","spaces" to "drive","pageSize" to "100","fields" to "nextPageToken,incompleteSearch,files($FIELDS)")
            if(page.isNotEmpty())params.add("pageToken" to page)
            val o=json("GET",API+"files?"+q(*params.toTypedArray()))
            require(!o.optBoolean("incompleteSearch")){"Drive search was incomplete; retry"}
            val rows=o.getJSONArray("files");for(i in 0 until rows.length())result.add(rows.getJSONObject(i))
            require(result.size<=20000){"Too many Drive objects"};page=o.optString("nextPageToken");require(page.isEmpty() || seen.add(page) && seen.size<=300){"Invalid Drive page sequence"}
        }while(page.isNotEmpty())
        return result
    }
    private fun privateID(o:JSONObject,parent:String?,name:String,kind:String):String{
        require(o.opt("ownedByMe")==true && o.opt("shared")==false && o.opt("trashed")==false && o.opt("name")==name && o.optJSONObject("appProperties")?.opt("msp_kind")==kind){"Non-private or unexpected Drive object"}
        if(parent!=null){val p=o.optJSONArray("parents");require(p!=null && p.length()==1 && p.opt(0)==parent){"Unexpected Drive object folder"}}
        return id(o.getString("id"))
    }
    /** Some list responses omit identity fields. Read that exact ID, and
     * reject any conflicting identity/privacy data before using the object. */
    private fun listed(entry:JSONObject,parent:String?,name:String?,kind:String):JSONObject {
        val fid=id(entry.getString("id"))
        val identity=listOf("name","mimeType","ownedByMe","shared","trashed")
        val incomplete=identity.any{!entry.has(it)} ||
            entry.optJSONObject("appProperties")?.has("msp_kind")!=true ||
            (parent!=null && !entry.has("parents"))
        val row=if(incomplete){
            val fresh=metadata(fid)
            for(key in identity){
                if(entry.has(key))require(entry.opt(key)==fresh.opt(key)){"Drive metadata identity mismatch"}
            }
            if(entry.has("parents")){
                val old=entry.optJSONArray("parents");val current=fresh.optJSONArray("parents")
                require(old!=null && current!=null && old.length()==current.length() &&
                    (0 until old.length()).all{old.opt(it)==current.opt(it)}){"Drive metadata identity mismatch"}
            }
            if(entry.has("appProperties")){
                val properties=entry.optJSONObject("appProperties")
                require(properties!=null && (!properties.has("msp_kind") || properties.opt("msp_kind")==kind)){"Non-private or unexpected Drive object"}
            }
            fresh
        }else entry
        privateID(row,parent,name ?: (row.opt("name") as? String ?: error("Drive object name missing")),kind)
        return row
    }
    private fun root(create:Boolean):String?{
        val f=prop("root-v1")+" and mimeType = '$FOLDER'"
        var rows=list(f)
        if(rows.isEmpty() && create){
            json("POST",API+"files?"+q("fields" to FIELDS),JSONObject().put("name",ROOT).put("mimeType",FOLDER).put("appProperties",JSONObject().put("msp_kind","root-v1")))
            rows=list(f)
        }
        require(rows.size<=1){"Duplicate project folders; stop sync"}
        return rows.firstOrNull()?.let{
            val row=listed(it,null,ROOT,"root-v1")
            require(row.getString("mimeType")==FOLDER){"Unexpected Drive project folder type"}
            privateID(row,null,ROOT,"root-v1")
        }
    }
    private fun find(root:String,name:String,kind:String):JSONObject?{
        val rows=list("'"+id(root)+"' in parents and name = '$name' and "+prop(kind))
        require(rows.size<=1){"Duplicate immutable object"}
        return rows.firstOrNull()?.let{listed(it,root,name,kind)}
    }
    // Drive may classify stored byte files by content. Never accept native Docs, shortcuts,
    // folders or an invalid MIME type; content identity is the exact SHA-256 and byte count.
    private fun binaryMime(o:JSONObject):Boolean {
        val mime=o.optString("mimeType").lowercase(java.util.Locale.ROOT)
        return mime.matches(Regex("[a-z0-9!#^_.+-]+/[a-z0-9!#^_.+-]+")) && !mime.startsWith("application/vnd.google-apps.")
    }
    private fun metadata(fid:String):JSONObject {
        val safe=id(fid)
        return json("GET",API+"files/"+safe+"?"+q("fields" to FIELDS)).also{
            require(it.getString("id")==safe){"Drive metadata identity mismatch"}
        }
    }
    private fun completeMetadata(o:JSONObject):Boolean =
        o.optString("sha256Checksum").matches(Regex("[0-9a-fA-F]{64}")) &&
        o.optString("size").toLongOrNull()!=null
    private fun freshMetadata(fid:String):JSONObject {
        var row=metadata(fid)
        for(delay in listOf(250L,1000L,2000L)){
            if(completeMetadata(row))break
            checkCancel();Thread.sleep(delay);checkCancel();row=metadata(fid)
        }
        return row
    }
    private fun verifiedBytes(o:JSONObject,root:String,name:String,kind:String,hash:String,size:Long):String{
        val fid=privateID(o,root,name,kind)
        require(binaryMime(o)){"Drive object is not a stored binary file"}
        val actual=o.optString("sha256Checksum").lowercase(java.util.Locale.ROOT)
        require(actual.matches(Regex("[0-9a-f]{64}"))){"Drive SHA-256 metadata unavailable"}
        require(actual==digest(hash)){"Cloud SHA-256 mismatch"}
        val count=o.optString("size").toLongOrNull()
        require(count!=null){"Drive size metadata unavailable"}
        require(count==size){"Cloud file size mismatch"}
        return fid
    }
    private fun verify(o:JSONObject,root:String,name:String,kind:String,hash:String,size:Long):String{
        val fid=privateID(o,root,name,kind)
        val actual=o.optString("sha256Checksum").lowercase(java.util.Locale.ROOT)
        val row=if(binaryMime(o) && actual==digest(hash) && o.optString("size").toLongOrNull()==size)o else freshMetadata(fid)
        return verifiedBytes(row,root,name,kind,hash,size)
    }
    private fun revisionMetadata(o:JSONObject):JSONObject =
        if(completeMetadata(o) && binaryMime(o))o else freshMetadata(id(o.getString("id")))
    private fun checksum(o:JSONObject):String {
        val hash=o.optString("sha256Checksum").lowercase(java.util.Locale.ROOT)
        require(hash.matches(Regex("[0-9a-f]{64}"))){"Drive SHA-256 metadata unavailable"}
        return hash
    }
    private fun upload(root:String,name:String,kind:String,file:File,hash:String,size:Long){
        find(root,name,kind)?.let{verify(it,root,name,kind,hash,size);return}
        val meta=JSONObject().put("name",name).put("mimeType","application/octet-stream").put("parents",JSONArray(listOf(root))).put("appProperties",JSONObject().put("msp_kind",kind))
        val r=call("POST",UP+"?"+q("uploadType" to "resumable","fields" to FIELDS),mapOf("Content-Type" to "application/json","X-Upload-Content-Type" to "application/octet-stream","X-Upload-Content-Length" to size.toString()),meta.toString().toByteArray())
        require(r.code in 200..201)
        val location=r.header("Location")?:error("Missing upload location")
        val u=URL(location);require(u.protocol=="https" && u.host=="www.googleapis.com" && u.path=="/upload/drive/v3/files" && u.userInfo==null && u.ref==null && u.port in listOf(-1,443) && u.query.orEmpty().split('&').any{it.startsWith("upload_id=")}){"Untrusted upload location"}
        RandomAccessFile(file,"r").use{input->
            require(input.length()==size);var pos=0L
            while(pos<size){
                val n=minOf(CHUNK.toLong(),size-pos).toInt();val b=ByteArray(n);input.readFully(b);val end=pos+n-1
                val ack=call("PUT",location,mapOf("Content-Type" to "application/octet-stream","Content-Range" to "bytes $pos-$end/$size"),b)
                if(end+1<size)require(ack.code==308 && ack.header("Range")=="bytes=0-$end"){"Incomplete upload acknowledgement"}
                else{
                    require(ack.code in 200..201)
                    // Completion response can be partial/stale. Read independent metadata
                    // from the authenticated Drive API, then require exact byte identity.
                    val fid=id(ack.json().getString("id"))
                    verifiedBytes(freshMetadata(fid),root,name,kind,hash,size)
                }
                pos=end+1
            }
        }
    }
    private fun bounded(m:PortableProjectManifest):Long{var total=0L;for(n in m.assets.values){require(n<=LIMIT-total){"Project exceeds the portable storage limit"};total+=n};return total}
    fun publish(snapshot:File):Revision{
        val quota=quota();val f=File(snapshot,"manifest.json")
        require(f.isFile && f.length() in 1..4194304L)
        val raw=f.readBytes();val m=PortableProjectManifest.decode(raw);bounded(m);m.verifyAssets(snapshot,cancelled)
        val root=root(true)?:error("Cannot create project folder");val name=rev(m.projectId,m.revisionId);val hash=sha(raw)
        val existingRevision=find(root,name,"revision-v1")
        existingRevision?.let{verify(it,root,name,"revision-v1",hash,raw.size.toLong())}
        var missing=if(existingRevision==null)raw.size.toLong() else 0L
        for((h,n) in m.assets){
            val existing=find(root,"blob-$h","blob-v1")
            if(existing==null)missing+=n else verify(existing,root,"blob-$h","blob-v1",h,n)
        }
        require(quota.limit==null || missing<=quota.limit-quota.usage){"Not enough Drive storage"}
        for((h,n) in m.assets.toSortedMap())upload(root,"blob-$h","blob-v1",File(snapshot,PortableProjectManifest.assetRelativePath(h)),h,n)
        quota();require(root(false)==root && sha(f.readBytes())==hash)
        upload(root,name,"revision-v1",f,hash,raw.size.toLong())
        return Revision(m.projectId,m.revisionId)
    }
    fun revisions():List<Revision>{
        quota();val root=root(false)?:return emptyList()
        return list("'$root' in parents and "+prop("revision-v1")).map{entry->
            val o=revisionMetadata(listed(entry,root,null,"revision-v1"))
            val name=o.getString("name");val parts=name.removeSuffix(".json").split('_');require(parts.size==2 && rev(parts[0],parts[1])==name)
            val n=o.getString("size").toLong();require(n in 1..4194304L)
            verify(o,root,name,"revision-v1",checksum(o),n)
            Revision(parts[0],parts[1])
        }.also{require(it.distinct().size==it.size)}
    }
    /** Bounded, checksum-verified manifest-only listing. No audio is downloaded. */
    fun catalog():List<CatalogEntry>{
        val revisions=revisions();require(revisions.size<=200){"Cloud catalog exceeds 200 revisions; pagination UI is not ready"}
        val root=root(false)?:return emptyList()
        val rows=revisions.map{r->
            val name=rev(r.projectId,r.revisionId)
            val o=revisionMetadata(find(root,name,"revision-v1")?:error("Revision disappeared"))
            val size=o.getString("size").toLong();val hash=checksum(o);require(size in 1..4194304L)
            val fid=verify(o,root,name,"revision-v1",hash,size)
            val data=call("GET",API+"files/"+fid+"?alt=media",mapOf("Range" to "bytes=0-"+(size-1)))
            require((data.code==200 || data.code==206 && data.header("Content-Range")=="bytes 0-"+(size-1)+"/"+size) && data.data.size.toLong()==size && sha(data.data)==hash)
            val m=PortableProjectManifest.decode(data.data);require(m.projectId==r.projectId && m.revisionId==r.revisionId)
            val p=JSONObject(m.json)
            CatalogEntry(r.projectId,r.revisionId,p.getString("name"),p.getLong("modifiedMs"),
                runCatching{bounded(m)}.getOrNull(),requiredPresets(p).map{it.copy(cloudBytes=m.assets[it.sha256])},sha(m.json.toByteArray(Charsets.UTF_8)))
        }
        quota();require(root(false)==root)
        return rows.sortedWith(compareByDescending<CatalogEntry>{it.modifiedMs}.thenBy{it.revisionId})
    }
    private fun download(fid:String,file:File,size:Long,hash:String){
        val md=MessageDigest.getInstance("SHA-256")
        FileOutputStream(file).use{out->
            var pos=0L
            while(pos<size){
                val end=minOf(size-1,pos+CHUNK-1)
                val r=call("GET",API+"files/"+id(fid)+"?alt=media",mapOf("Range" to "bytes=$pos-$end"))
                require((r.code==206 && r.header("Content-Range")=="bytes $pos-$end/$size" || r.code==200 && pos==0L && end==size-1) && r.data.size.toLong()==end-pos+1){"Invalid download range"}
                md.update(r.data);out.write(r.data);pos=end+1
            };out.fd.sync()
        }
        require(hex(md.digest())==hash){"Downloaded checksum mismatch"}
    }
    /** Download only an exact SoundFont explicitly referenced by the chosen private revision.
     * No inferred public URL, no arbitrary Drive ID, no sharing and no mutation. */
    fun fetchRequiredSoundFont(project:String,revision:String,fontSha:String,destination:File):File{
        val dest=PortableStoragePath.newDestination(destination)
        val wanted=digest(fontSha)
        quota();val root=root(false)?:error("No cloud project folder")
        val name=rev(project,revision)
        val f=revisionMetadata(find(root,name,"revision-v1")?:error("Revision missing"))
        val size=f.getString("size").toLong();val hash=checksum(f)
        require(size in 1..4194304L){"Invalid cloud revision size"}
        val fid=verify(f,root,name,"revision-v1",hash,size)
        val stage=Files.createTempDirectory(dest.parentFile.toPath(),".drive-font-").toFile()
        try{
            val mf=File(stage,"manifest.json");download(fid,mf,size,hash)
            val m=PortableProjectManifest.decode(mf.readBytes())
            require(m.projectId==project && m.revisionId==revision){"Cloud revision identity mismatch"}
            require(requiredPresets(JSONObject(m.json)).any{it.sha256==wanted}){"SoundFont not required by this revision"}
            val bytes=m.assets[wanted]?:error("This revision references the SoundFont but does not contain its file. Select the exact SF2 from device or Drive.")
            require(bytes in 12L..1_500_000_000L){"SoundFont size outside Android limits"}
            require(stage.usableSpace>=bytes){"Not enough free space for SoundFont download"}
            val blob=find(root,"blob-$wanted","blob-v1")?:error("Required SoundFont cloud file missing")
            val file=File(stage,"required.sf2")
            download(verify(blob,root,"blob-$wanted","blob-v1",wanted,bytes),file,bytes,wanted)
            quota();require(root(false)==root){"Private Drive folder changed during SoundFont download"}
            checkCancel();PortableStoragePath.newDestination(dest);Files.move(file.toPath(),dest.toPath())
            return dest
        }finally{stage.deleteRecursively()}
    }
    fun fetch(project:String,revision:String,destination:File):PortableProjectManifest{
        val dest=PortableStoragePath.newDestination(destination)
        quota();val root=root(false)?:error("No cloud project folder")
        val name=rev(project,revision);val f=revisionMetadata(find(root,name,"revision-v1")?:error("Revision missing"))
        val size=f.getString("size").toLong();val hash=checksum(f);require(size in 1..4194304L){"Invalid cloud revision size"}
        val fid=verify(f,root,name,"revision-v1",hash,size)
        val stage=Files.createTempDirectory(dest.parentFile.toPath(),".drive-import-").toFile()
        try{
            val mf=File(stage,"manifest.json");download(fid,mf,size,hash)
            val m=PortableProjectManifest.decode(mf.readBytes())
            require(m.projectId==project && m.revisionId==revision){"Cloud revision identity mismatch"}
            require(stage.usableSpace>=bounded(m)){"Not enough free device storage to download this project"}
            check(File(stage,"blobs").mkdir())
            for((h,n) in m.assets.toSortedMap()){
                val o=find(root,"blob-$h","blob-v1")?:error("Asset missing")
                download(verify(o,root,"blob-$h","blob-v1",h,n),File(stage,PortableProjectManifest.assetRelativePath(h)),n,h)
            }
            m.verifyAssets(stage,cancelled);quota();require(root(false)==root){"Private Drive project folder changed during restore"};checkCancel()
            // Recheck the leaf after the transfer. Files.move also refuses an existing target.
            PortableStoragePath.newDestination(dest)
            Files.move(stage.toPath(),dest.toPath());return m
        }finally{stage.deleteRecursively()}
    }
}
