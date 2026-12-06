package com.musicstudiopro.bollywood

import android.content.Context
import android.app.AlertDialog
import android.widget.*
import android.text.InputType

/** UI-thread editor. Catalog discovery and rendering belong to the worker-thread owner. */
class BollywoodLayerPanel(
    private val context: Context,
    private val session: BollywoodLayerSession,
    private val entries: List<BollywoodSoundCatalog.Entry>,
    private val songBpm: Double?,
    private val onChanged: () -> Unit,
    private val onRender: (Long, List<BollywoodAudioRenderer.Sound>) -> Unit,
    private val onSkip: () -> Unit
) {
    val view = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
    private val rows = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
    private val status = TextView(context)
    private val timeline = BollywoodTimelineView(context,session.durationMs,{ edit(it,false) },{ session.update(it); changed() })
    init {
        view.addView(TextView(context).apply { text = "Add New Bollywood Sound (optional)"; textSize = 20f })
        view.addView(status)
        button(view,"Add sound layer") { choose() }
        view.addView(TextView(context).apply { text = "Timeline: tap to edit, drag to move, drag edges to trim." })
        view.addView(timeline,LinearLayout.LayoutParams(-1,-2))
        view.addView(rows)
        button(view,"Undo") { if(session.undo()) changed() }
        button(view,"Redo") { if(session.redo()) changed() }
        button(view,"Render Bollywood preview") {
            val layers = session.snapshot()
            if(layers.isEmpty()) { status.text = "Add a layer or skip."; return@button }
            onRender(session.revision,layers.map {
                BollywoodAudioRenderer.Sound(it,it.note,it.cycleMs,it.sourceBpm,it.velocity)
            })
        }
        button(view,"Skip — keep confirmed replacement") { session.skip(); changed(); onSkip() }
        refresh()
    }
    private fun button(parent: LinearLayout, label: String, action: () -> Unit) {
        parent.addView(Button(context).apply { text = label; setOnClickListener { action() } })
    }
    private fun changed() { refresh(); onChanged() }
    private fun refresh() {
        val layers = session.snapshot()
        timeline.setLayers(layers,layers.map { layer -> entries.firstOrNull { it.preset.bank==layer.bank && it.preset.program==layer.program }?.preset?.name ?: "Unavailable preset" })
        rows.removeAllViews()
        status.text = if(entries.isEmpty()) "Verified SSCANINDIA SoundFont not found. Import it or skip."
            else "${session.snapshot().size} additional layers"
        for(layer in session.snapshot()) {
            val entry = entries.firstOrNull { it.preset.bank==layer.bank && it.preset.program==layer.program }
            val name = entry?.preset?.name ?: "Unavailable preset"
            rows.addView(TextView(context).apply { text = "$name: ${formatTime(layer.startMs)}–${formatTime(layer.endMs)}" })
            button(rows,"Edit $name") { edit(layer,false) }
            button(rows,"Remove $name") { session.remove(layer.id); changed() }
        }
    }
    private fun choose() {
        if(entries.isEmpty()) return
        val root = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
        val search = EditText(context).apply { hint = "Search sounds" }
        val list = ListView(context)
        root.addView(search); root.addView(list,LinearLayout.LayoutParams(-1,400))
        var matches = entries
        fun filter(q: String) {
            matches = entries.filter { it.preset.name.contains(q,true) }
            list.adapter = ArrayAdapter(context,android.R.layout.simple_list_item_1,
                matches.map { "${it.preset.name} [${it.preset.bank}:${it.preset.program}]" })
        }
        filter("")
        search.addTextChangedListener(object: android.text.TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) { filter(s.toString()) }
            override fun afterTextChanged(s: android.text.Editable?) {}
        })
        val dialog = AlertDialog.Builder(context).setTitle("Choose Bollywood sound").setView(root)
            .setNegativeButton("Cancel",null).create()
        list.setOnItemClickListener { _,_,position,_ ->
            val entry = matches[position]
            dialog.dismiss()
            edit(BollywoodLayerSession.Layer(bank=entry.preset.bank,program=entry.preset.program,
                startMs=0,endMs=session.durationMs,sourceBpm=entry.bpmHint?.toDouble(),
                note=if(entry.preset.bank==128) 36 else 60),true)
        }
        dialog.show()
    }
    private fun formatTime(ms: Long): String {
        val base = String.format(java.util.Locale.ROOT,"%02d:%02d",ms/60000,(ms/1000)%60)
        return if (ms%1000 == 0L) base else base + String.format(java.util.Locale.ROOT,".%03d",ms%1000).trimEnd('0')
    }
    private fun parseTime(value: String): Long? {
        val match = Regex("([0-9]+):([0-5]?[0-9])(?:[.]([0-9]{1,3}))?").matchEntire(value.trim()) ?: return null
        val minutes = match.groupValues[1].toLongOrNull() ?: return null
        val seconds = match.groupValues[2].toLong()
        val fraction = match.groupValues[3].padEnd(3,'0').toLong()
        val remainder = seconds*1000+fraction
        if (minutes > (Long.MAX_VALUE-remainder)/60000) return null
        return minutes*60000+remainder
    }
    private fun edit(layer: BollywoodLayerSession.Layer, adding: Boolean) {
        val root = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL; setPadding(24,8,24,8) }
        fun field(label: String, value: Any?): EditText {
            root.addView(TextView(context).apply { text = label })
            return EditText(context).apply {
                inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL or InputType.TYPE_NUMBER_FLAG_SIGNED
                setText(value?.toString().orEmpty()); root.addView(this)
            }
        }
        fun timeField(label: String, ms: Long): EditText {
            root.addView(TextView(context).apply { text = "$label (mm:ss)" })
            return EditText(context).apply {
                inputType = InputType.TYPE_CLASS_TEXT
                keyListener = android.text.method.DigitsKeyListener.getInstance("0123456789:.")
                setSingleLine(true)
                hint="00:00"
                setText(formatTime(ms))
                root.addView(this)
            }
        }
        val start=timeField("Start",layer.startMs); val end=timeField("End",layer.endMs)
        fun slider(label: String, maximum: Int, initial: Int, display: (Int)->String): SeekBar {
            val title = TextView(context)
            root.addView(title)
            return SeekBar(context).apply {
                max=maximum; progress=initial.coerceIn(0,maximum)
                title.text="$label: ${display(progress)}"
                contentDescription=label
                setOnSeekBarChangeListener(object: SeekBar.OnSeekBarChangeListener {
                    override fun onProgressChanged(bar: SeekBar?, value: Int, fromUser: Boolean) { title.text="$label: ${display(value)}" }
                    override fun onStartTrackingTouch(bar: SeekBar?) {}
                    override fun onStopTrackingTouch(bar: SeekBar?) {}
                })
                root.addView(this)
            }
        }
        val volume=slider("Volume",200,kotlin.math.round(layer.volume*100).toInt()) { "$it%" }
        val pan=slider("Pan",200,kotlin.math.round(layer.pan*100).toInt()+100) { if(it==100) "Center" else if(it<100) "Left ${100-it}%" else "Right ${it-100}%" }
        val pitch=slider("Pitch",48,layer.transpose+24) { "${it-24} semitones" }
        val note=field("MIDI trigger note (0–127; verify by listening)",layer.note)
        val cycle=timeField("Source cycle duration",layer.cycleMs)
        val velocity=field("Velocity (1–127)",layer.velocity)
        val source=field("Source BPM (optional; verify hint)",layer.sourceBpm)
        val target=field("Target BPM (blank disables sync)",layer.targetBpm)
        button(root,"Use song BPM") { if(songBpm!=null) target.setText(songBpm.toString()) }
        val repeat=CheckBox(context).apply { text="Repeat / loop"; isChecked=layer.repeat; root.addView(this) }
        root.addView(TextView(context).apply { text="Sound placement preview (edit timing above)" })
        val placement = BollywoodTimelineView(context,session.durationMs,{},{}).apply {
            isEnabled=false
        }
        root.addView(placement,LinearLayout.LayoutParams(-1,-2))
        val presetName = entries.firstOrNull { it.preset.bank==layer.bank && it.preset.program==layer.program }?.preset?.name ?: "Sound"
        fun updatePlacement() {
            val first = parseTime(start.text.toString()) ?: return
            val last = parseTime(end.text.toString()) ?: return
            val cycleValue = parseTime(cycle.text.toString()) ?: return
            if(first<0 || last<=first || last>session.durationMs || cycleValue !in 40..120000) return
            val sourceValue=source.text.toString().toDoubleOrNull()?.takeIf { it in 30.0..300.0 }
            val targetValue=target.text.toString().toDoubleOrNull()?.takeIf { it in 30.0..300.0 }
            placement.setLayers(listOf(layer.copy(startMs=first,endMs=last,cycleMs=cycleValue,
                sourceBpm=sourceValue,targetBpm=targetValue,repeat=repeat.isChecked)),listOf(presetName))
        }
        val timingWatcher=object: android.text.TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) { updatePlacement() }
            override fun afterTextChanged(s: android.text.Editable?) {}
        }
        listOf(start,end,cycle,source,target).forEach { it.addTextChangedListener(timingWatcher) }
        repeat.setOnCheckedChangeListener { _,_ -> updatePlacement() }
        updatePlacement()
        val error=TextView(context); root.addView(error)
        val scroll=ScrollView(context).apply { addView(root) }
        val dialog=AlertDialog.Builder(context).setTitle("Sound layer settings").setView(scroll)
            .setPositiveButton("Save",null).setNegativeButton("Cancel",null).create()
        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                runCatching {
                    fun optional(f: EditText): Double? = f.text.toString().trim().let { if(it.isEmpty()) null else it.toDouble() }
                    val next=layer.copy(startMs=requireNotNull(parseTime(start.text.toString())),endMs=requireNotNull(parseTime(end.text.toString())),
                        volume=volume.progress/100.0,pan=(pan.progress-100)/100.0,
                        transpose=pitch.progress-24,note=note.text.toString().toInt(),
                        cycleMs=requireNotNull(parseTime(cycle.text.toString())),velocity=velocity.text.toString().toInt(),
                        sourceBpm=optional(source),targetBpm=optional(target),repeat=repeat.isChecked)
                    if(adding) session.add(next) else session.update(next)
                }.onSuccess { dialog.dismiss(); changed() }
                 .onFailure { error.text="Invalid settings: use mm:ss (optional fractional seconds), valid ranges and source BPM." }
            }
        }
        dialog.show()
    }
}
