import Foundation

/// Identify the original project audio without requiring an existing separation.
public enum OriginalIdentification {
    public static func run(project:URL,source:URL,job:URL,python:URL,script:URL,assets:URL,apk:String,token:JobCancellation)throws->Identification{
        defer{try? FileManager.default.removeItem(at:job)}
        let root=project.resolvingSymlinksInPath().standardizedFileURL
        guard job.resolvingSymlinksInPath().deletingLastPathComponent()==root.appendingPathComponent("AnalysisJobs"),
              source.resolvingSymlinksInPath().deletingLastPathComponent()==root,
              source.lastPathComponent.hasPrefix("source."),
              FileManager.default.isExecutableFile(atPath:python.path),
              FileManager.default.fileExists(atPath:script.path),!apk.isEmpty else{throw StudioError.invalid("Configure verified original audio and analysis worker")}
        _=try CanonicalAudio.convert(source,to:job.appendingPathComponent("input.wav"),cancelled:{token.isCancelled})
        let config:[String:Any]=["project":root.path,"source":"AnalysisJobs/"+job.lastPathComponent+"/input.wav","mode":"identify-original","assets":assets.path,"original_apk":apk]
        let configURL=job.appendingPathComponent("job.json")
        try JSONSerialization.data(withJSONObject:config).write(to:configURL,options:.atomic)
        try AIJob.executeWorker(python:python,script:script,config:configURL,job:job,token:token)
        let result=try JSONDecoder().decode(Identification.self,from:Data(contentsOf:job.appendingPathComponent("result.json")))
        try result.validate()
        if token.isCancelled{throw CancellationError()}
        return result
    }
}
