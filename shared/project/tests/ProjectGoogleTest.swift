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
    try driveFailureTest()
    print("MAC_PROJECT_GOOGLE_POLICY PASS")
}

private func driveFailureTest() throws {
    let fm = FileManager.default
    let temp = fm.temporaryDirectory.appendingPathComponent("msp-drive-" + UUID().uuidString)
    try fm.createDirectory(at: temp, withIntermediateDirectories: false)
    defer { try? fm.removeItem(at: temp) }
    let script = temp.appendingPathComponent("reply.sh")
    let row: [String: Any] = ["subject": "fixture", "email": "fixture@example.com",
                              "accessToken": "synthetic-token",
                              "expiresAtMs": Int64(Date().timeIntervalSince1970 * 1000) + 60_000]
    let session = try ProjectGoogleSession.decode(JSONSerialization.data(withJSONObject: row),
                                                 expected: "fixture@example.com")
    for reason in ["Drive size metadata unavailable", "unexpected synthetic-token"] {
        let stub = """
        cat > /dev/null
        echo '{"ok":false,"error":"\(reason)"}'
        exit 1
        """
        try stub.write(to: script, atomically: true, encoding: .utf8)
        do {
            _ = try ProjectDriveStorage.quota(session: session, python: URL(fileURLWithPath: "/bin/sh"),
                                              script: script, cancelFlag: temp.appendingPathComponent("cancel"))
            fatalError("Drive failure accepted")
        } catch {
            let message = error.localizedDescription
            precondition(!message.contains("Invalid portable project") && !message.contains("synthetic-token"))
            if reason.hasPrefix("Drive") { precondition(message == reason) }
            else { precondition(message.hasPrefix("Google Drive")) }
        }
    }
    print("MAC_DRIVE_ERROR_FILTER PASS")
}

func cloudOwnerTest()throws{
    let fm=FileManager.default,root=fm.temporaryDirectory.appendingPathComponent("cloud-owner-"+UUID().uuidString)
    try fm.createDirectory(at:root,withIntermediateDirectories:false)
    defer{try? fm.removeItem(at:root)}
    try ProjectCloudOwner.bind(directory:root,subject:"fixture-account")
    try ProjectCloudOwner.bind(directory:root,subject:"fixture-account")
    var rejected=false
    do{try ProjectCloudOwner.bind(directory:root,subject:"other-account")}catch{rejected=true}
    guard rejected,try String(contentsOf:root.appendingPathComponent("cloud-owner"),encoding:.utf8)=="fixture-account" else{fatalError("Account ownership mismatch")}
    print("MAC_MANUAL_CLOUD_OWNER PASS")
}
