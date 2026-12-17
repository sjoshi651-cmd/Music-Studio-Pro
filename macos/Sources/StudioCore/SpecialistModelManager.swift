import Foundation

public struct SpecialistModelStatus:Codable,Identifiable,Equatable {
    public let target:String
    public let status:String
    public let detail:String
    public var id:String{target}
}
public struct SpecialistModelReport:Codable {public let rows:[SpecialistModelStatus]}
public enum SpecialistModelManager {
    public static func run(python:URL,script:URL,assets:URL,apk:URL,source:URL?,oauthClient:URL? = nil,targets:[String],job:URL,token:JobCancellation)throws->[SpecialistModelStatus]{
        guard !targets.isEmpty,Set(targets).count==targets.count,Set(targets).isSubset(of:Set(AIJob.targets)) else{throw StudioError.invalid("Invalid model selection")}
        let config:[String:Any]=["mode":oauthClient != nil ? "download":(source==nil ? "verify":"import"),"oauth_client":oauthClient?.path ?? "","assets":assets.path,"apk":apk.path,"source":source?.path ?? "","targets":targets]
        let url=job.appendingPathComponent("job.json")
        try JSONSerialization.data(withJSONObject:config).write(to:url,options:.atomic)
        try AIJob.executeWorker(python:python,script:script,config:url,job:job,token:token)
        let report=try JSONDecoder().decode(SpecialistModelReport.self,from:Data(contentsOf:job.appendingPathComponent("result.json")))
        guard report.rows.count==targets.count,Set(report.rows.map{$0.target})==Set(targets),report.rows.allSatisfy({["verified","missing","rejected"].contains($0.status)}) else{throw StudioError.invalid("Incomplete model verification report")}
        return report.rows
    }
}
