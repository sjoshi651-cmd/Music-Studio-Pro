package com.musicstudiopro.portable

import org.json.JSONObject
import java.net.URL
import javax.net.ssl.HttpsURLConnection

/** Project authorization is independent of AI model downloads. Only verified
 * account identity and the short-lived token are held in process memory. */
internal class ProjectGoogleSession private constructor(
    val subject:String,val email:String,private val token:String,private val expiresAt:Long
){
    fun accessToken(now:Long=System.currentTimeMillis()):String{
        require(now<expiresAt){"Project Google session expired; sign in again"}
        return token
    }
    fun active(now:Long=System.currentTimeMillis())=now<expiresAt
    override fun toString()="ProjectGoogleSession(redacted)"
    companion object{
        const val DRIVE_SCOPE="https://www.googleapis.com/auth/drive.file"
        const val EMAIL_SCOPE="https://www.googleapis.com/auth/userinfo.email"
        val scopes=listOf(DRIVE_SCOPE,"openid",EMAIL_SCOPE)
        fun validateIdentity(response:JSONObject,expected:String,token:String,granted:Collection<String>,now:Long=System.currentTimeMillis()):ProjectGoogleSession{
            require(DRIVE_SCOPE in granted && token.length in 1..8192 && token.none{it.isWhitespace() || it.isISOControl()}){"Project Drive permission not granted"}
            val sub=response.getString("sub");val email=response.getString("email")
            require(sub.matches(Regex("[A-Za-z0-9_-]{1,255}")) && response.get("email_verified")==true && email.length in 3..320 && email.contains('@') && email.none{it.isWhitespace() || it.isISOControl()}){"Google identity could not be verified"}
            require(email.equals(expected.trim(),ignoreCase=true)){"Wrong Google account; choose the intended project account"}
            // Android AuthorizationResult does not expose the token lifetime. Limit
            // local reuse; a future Drive HTTP 401 must also invalidate the session.
            return ProjectGoogleSession(sub,email,token,now+45*60*1000L)
        }
        fun authorize(token:String,granted:Collection<String>,expected:String):ProjectGoogleSession{
            require(DRIVE_SCOPE in granted && token.length in 1..8192 && token.none{it.isWhitespace() || it.isISOControl()})
            val c=URL("https://openidconnect.googleapis.com/v1/userinfo").openConnection() as HttpsURLConnection
            try{
                c.instanceFollowRedirects=false;c.connectTimeout=15000;c.readTimeout=15000
                c.setRequestProperty("Authorization","Bearer "+token)
                c.setRequestProperty("Accept","application/json")
                require(c.responseCode==200){"Google account verification failed; sign in again"}
                val data=c.inputStream.use{input->
                    val out=java.io.ByteArrayOutputStream();val b=ByteArray(4096)
                    while(true){val n=input.read(b);if(n<0)break;require(out.size()+n<=32768);out.write(b,0,n)}
                    out.toByteArray()
                }
                return validateIdentity(JSONObject(data.toString(Charsets.UTF_8)),expected,token,granted)
            }finally{c.disconnect()}
        }
    }
}
