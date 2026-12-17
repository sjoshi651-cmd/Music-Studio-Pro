package com.musicstudiopro.portable
import org.json.JSONObject
fun projectLoginTest(){
    val now=1700000000000L
    val identity=JSONObject().put("sub","fixture-account").put("email","fixture@example.com").put("email_verified",true)
    val scope=listOf(ProjectGoogleSession.DRIVE_SCOPE)
    val session=ProjectGoogleSession.validateIdentity(identity,"FIXTURE@example.com","synthetic-token",scope,now)
    check(session.subject=="fixture-account" && session.active(now) && session.accessToken(now)=="synthetic-token")
    check(!session.toString().contains("synthetic-token"))
    fun reject(f:()->Unit){check(runCatching{f()}.isFailure)}
    reject{ProjectGoogleSession.validateIdentity(identity,"other@example.com","synthetic-token",scope,now)}
    reject{ProjectGoogleSession.validateIdentity(identity,"fixture@example.com","synthetic-token",emptyList(),now)}
    reject{ProjectGoogleSession.validateIdentity(JSONObject(identity.toString()).put("email_verified",false),"fixture@example.com","synthetic-token",scope,now)}
    reject{ProjectGoogleSession.validateIdentity(identity,"fixture@example.com","invalid\nheader",scope,now)}
    reject{session.accessToken(now+46*60*1000)}
    println("ANDROID_PROJECT_GOOGLE_POLICY PASS")
}
