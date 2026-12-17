import Foundation
func projectGoogleTest()throws{
    let now=Int64(1700000000000)
    let row:[String:Any]=["subject":"fixture-account","email":"fixture@example.com","accessToken":"synthetic-token","expiresAtMs":now+1000]
    let data=try JSONSerialization.data(withJSONObject:row)
    let value=try ProjectGoogleSession.decode(data,expected:"FIXTURE@example.com",now:now)
    precondition(value.subject=="fixture-account" && !value.description.contains("synthetic-token"))
    func reject(_ f:()throws->Void){do{try f();fatalError("Invalid Google session accepted")}catch{}}
    reject{_ = try ProjectGoogleSession.decode(data,expected:"other@example.com",now:now)}
    reject{_ = try ProjectGoogleSession.decode(data,expected:"fixture@example.com",now:now+2000)}
    var invalid=row;invalid["accessToken"]="invalid\nheader"
    let bad=try JSONSerialization.data(withJSONObject:invalid)
    reject{_ = try ProjectGoogleSession.decode(bad,expected:"fixture@example.com",now:now)}
    print("MAC_PROJECT_GOOGLE_POLICY PASS")
}
