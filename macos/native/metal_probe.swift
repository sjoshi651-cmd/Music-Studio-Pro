import Foundation
import Metal

let devices = MTLCopyAllDevices()
let result:[String:Any] = [
    "device_count":devices.count,
    "devices":devices.map{["name":$0.name,"unified_memory":$0.hasUnifiedMemory]},
    "scope":"Metal device visibility only; not proof of Core ML GPU execution"
]
let data = try JSONSerialization.data(withJSONObject:result,options:[.prettyPrinted,.sortedKeys])
FileHandle.standardOutput.write(data)
