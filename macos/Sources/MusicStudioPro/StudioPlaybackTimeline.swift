import SwiftUI
import AVFoundation

/// Shared AVAudioPlayer timeline. One player means one synchronized group clock.
@MainActor struct StudioPlaybackTimeline:View {
    let player:AVAudioPlayer
    @State private var position:Double=0
    @State private var dragging=false
    @State private var loop=false
    @State private var begin:Double=0
    @State private var end:Double=0
    private var duration:Double {max(0,player.duration)}
    private func stamp(_ s:Double)->String {String(format:"%d:%02d",Int(max(0,s))/60,Int(max(0,s))%60)}
    private func seek(_ delta:Double){position=min(duration,max(0,player.currentTime+delta));player.currentTime=position}
    var body:some View {
        VStack(alignment:.leading,spacing:6) {
            HStack {
                Text(stamp(position)).monospacedDigit()
                Slider(value:Binding(get:{min(position,duration)},set:{v in position=v;player.currentTime=v}),in:0...max(0.001,duration),onEditingChanged:{dragging=$0})
                Text(stamp(duration)).monospacedDigit()
            }
            HStack {
                Button("-10 sec"){seek(-10)}
                Button("+10 sec"){seek(10)}
                Toggle("Loop section",isOn:$loop).toggleStyle(.checkbox).disabled(end<=begin)
                Button("Set A"){begin=min(player.currentTime,duration);if end<=begin{loop=false}}
                Button("Set B"){end=min(player.currentTime,duration);if end<=begin{loop=false}}
                Text(stamp(begin)+" – "+stamp(end)).font(.caption)
            }
        }
        .task(id:ObjectIdentifier(player)) {
            position=player.currentTime;begin=0;end=duration;loop=false
            while !Task.isCancelled {
                if loop && end>begin && player.isPlaying && player.currentTime>=end {player.currentTime=begin}
                if !dragging {position=player.currentTime}
                try? await Task.sleep(nanoseconds:80_000_000)
            }
        }
    }
}
