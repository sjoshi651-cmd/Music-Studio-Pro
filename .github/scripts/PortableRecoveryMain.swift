import Foundation
// Only needed to compile the unrelated StudioWorkflow selection function on Linux.
enum AIJob {static let targets:[String]=[]}
func require(_ condition:Bool,_ message:String){if !condition{fatalError(message)}}
let fm=FileManager.default
let dir=fm.temporaryDirectory.appendingPathComponent(UUID().uuidString)
try fm.createDirectory(at:dir,withIntermediateDirectories:false)
defer{try? fm.removeItem(at:dir)}
let url=dir.appendingPathComponent("index.json")
let one=Data("1".utf8),two=Data("2".utf8),three=Data("3".utf8),bad=Data("damaged".utf8)
try RecoverableIndex.write(one,to:url)
try RecoverableIndex.write(two,to:url)
try bad.write(to:url)
try RecoverableIndex.write(three,to:url)
require(try Data(contentsOf:RecoverableIndex.backupURL(url))==one,"valid backup was overwritten")
require(try Data(contentsOf:url)==three,"new value was not published")
let files=try fm.contentsOfDirectory(at:dir,includingPropertiesForKeys:nil)
require(files.contains{ $0.lastPathComponent.contains(".damaged-") && (try? Data(contentsOf:$0))==bad },"damaged bytes not retained")
try bad.write(to:url)
let recovered=try RecoverableIndex.read(url){try JSONDecoder().decode(Int.self,from:$0)}
require(recovered==1,"backup recovery failed")
do{try RecoverableIndex.write(bad,to:url);fatalError("invalid outgoing JSON accepted")}catch{}
require(try Data(contentsOf:url)==one,"invalid outgoing JSON changed primary")
print("PASS: malformed primary preservation, backup preservation, recovery and invalid-write rejection")
