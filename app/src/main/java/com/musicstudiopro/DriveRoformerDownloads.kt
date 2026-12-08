package com.musicstudiopro

import android.content.Context
import android.net.Uri
import java.io.File
import java.net.URL
import javax.net.ssl.HttpsURLConnection
import org.json.JSONObject

/** Access token is supplied by the interactive authorization layer, never persisted here. */
object DriveRoformerDownloads {
    data class Entry(val target:String,val modelId:String,val manifestId:String,val manifestSha:String,val sha:String,val bytes:Long)
    fun parseCatalog(json:String):List<Entry>{
        val root=JSONObject(json)
        val mobile=root.optString("runtime_profile")=="mobile-fp32-q32-4s-v1"
        if(mobile) require(root.getLong("source_run")>0 && root.getBoolean("android_verified"))
        else require(root.optString("runtime_profile").isEmpty() && root.getLong("source_run")==47087195291L)
        val a=root.getJSONArray("models")
        require(a.length()==53)
        val entries=(0 until a.length()).map { i ->
            val m=a.getJSONObject(i)
            if(mobile) require(m.getBoolean("android_verified") && m.getLong("android_evidence_run")==root.getLong("source_run"))
            Entry(m.getString("target"),m.getString("model_file_id"),m.getString("manifest_file_id"),m.getString("manifest_sha256"),m.getString("onnx_sha256"),m.getLong("onnx_bytes")).also {
                require(it.target.matches(Regex("[a-z0-9_-]+")))
                require(listOf(it.modelId,it.manifestId).all { id->id.matches(Regex("[A-Za-z0-9_-]+")) })
                require(listOf(it.sha,it.manifestSha).all { sha->sha.matches(Regex("[a-f0-9]{64}")) })
                require(it.bytes in 1L..800L*1024*1024)
            }
        }
        require(entries.map{it.target}.toSet()==AdvancedStemPipeline.allTargets)
        require(entries.flatMap { listOf(it.modelId,it.manifestId) }.distinct().size==106)
        require(entries.map { it.sha }.distinct().size==53)
        require(entries.map { it.manifestSha }.distinct().size==53)
        return entries
    }
    @Synchronized fun install(context:Context,entry:Entry,token:String,paused:()->Boolean,progress:(Long,Long)->Unit):RoformerEngine.Model {
        require(token.isNotBlank())
        val store=RoformerModelStore(context)
        store.installed().firstOrNull{it.sha==entry.sha}?.let {
            if(runCatching {
                require(it.target==entry.target && it.file.length()==entry.bytes)
                ModelManager.verifyDigest(it.file,entry.sha)
                ModelManager.verifyDigest(File(it.file.parentFile,"manifest.json"),entry.manifestSha)
            }.isSuccess)return it
        }
        val base=if(store.preferSd()) context.getExternalFilesDirs(null).filterNotNull().firstOrNull {
            android.os.Environment.isExternalStorageRemovable(it) && android.os.Environment.getExternalStorageState(it)==android.os.Environment.MEDIA_MOUNTED
        } ?: error("SD card unavailable") else context.filesDir
        val dir=File(base,"drive-downloads/"+entry.sha)
        check(dir.isDirectory || dir.mkdirs())
        fun checkPause(){if(paused())throw ModelDownloadCatalog.Paused()}
        fun download(id:String,file:File,sha:String,limit:Long,expected:Long?,report:Boolean){
            require(id.matches(Regex("[A-Za-z0-9_-]+")))
            checkPause()
            if(file.isFile && runCatching{ModelManager.verifyDigest(file,sha)}.isSuccess){
                if(report)progress(file.length(),file.length())
                return
            }
            if(file.length()>limit || (expected!=null && file.length()>=expected)){
                check(file.delete()){"Cannot reset invalid download"}
            }
            val offset=file.length()
            require(offset<=limit)
            val c=URL("https://www.googleapis.com/drive/v3/files/"+id+"?alt=media").openConnection() as HttpsURLConnection
            try{
                c.instanceFollowRedirects=false;c.connectTimeout=30000;c.readTimeout=15000
                c.setRequestProperty("Authorization","Bearer "+token)
                c.setRequestProperty("Accept-Encoding","identity")
                if(offset>0)c.setRequestProperty("Range","bytes="+offset+"-")
                val code=c.responseCode
                val start:Long
                val total:Long
                if(code==206){
                    val m=Regex("bytes ([0-9]+)-([0-9]+)/([0-9]+)").matchEntire(c.getHeaderField("Content-Range").orEmpty()) ?: error("Invalid range")
                    start=m.groupValues[1].toLong();total=m.groupValues[3].toLong()
                    require(start==offset && m.groupValues[2].toLong()==total-1)
                }else if(code==200){start=0;total=c.contentLengthLong}
                else if(code==416 && offset>0){
                    check(file.delete()){"Cannot reset invalid partial download"}
                    error("Saved range expired; resume to restart this file")
                }
                else if(code==401 || code==403 || code==404)error("Google Drive access unavailable. Reauthorize the correct account; per-file permission may be required.")
                else error("Drive HTTP "+code)
                require(total in 1..limit && start<=total && (expected==null || total==expected))
                require(dir.usableSpace>=total-start)
                var done=start
                if(report)progress(done,total)
                c.inputStream.use{input->java.io.FileOutputStream(file,start>0).use{out->
                    val b=ByteArray(65536)
                    while(true){checkPause();val n=input.read(b);if(n<0)break;require(done+n<=total);out.write(b,0,n);done+=n;if(report)progress(done,total)}
                }}
                require(file.length()==total)
                try{ModelManager.verifyDigest(file,sha)}catch(e:IllegalArgumentException){file.delete();throw e}
            }finally{c.disconnect()}
        }
        val manifest=File(dir,"manifest.json")
        val model=File(dir,"model.onnx")
        download(entry.manifestId,manifest,entry.manifestSha,65536,null,false)
        download(entry.modelId,model,entry.sha,entry.bytes,entry.bytes,true)
        checkPause()
        val parsed=RoformerEngine.Model.read(model,manifest)
        require(parsed.target==entry.target && parsed.sha==entry.sha && !parsed.diagnostic)
        val installed=store.install(Uri.fromFile(model),Uri.fromFile(manifest),entry.sha)
        model.delete();manifest.delete();dir.delete()
        return installed
    }
}
