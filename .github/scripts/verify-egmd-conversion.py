"""Verify the pinned converted E-GMD graph against the supplied original weights.

No pickle/model-code execution; read TensorFlow checkpoint tensors and ONNX.
The reference computes the two drum branches independently (NHWC convolution,
inference BN, VALID frequency max pooling, forward/backward BasicLSTM).
"""
import hashlib
import pathlib
import sys
import zipfile
import numpy as np
import tensorflow as tf
import librosa
import onnx
import onnxruntime as ort

checkpoint, converted, work = map(pathlib.Path,sys.argv[1:])
def sha(path):
    with path.open("rb") as f:
        return hashlib.file_digest(f,"sha256").hexdigest()
assert sha(checkpoint)=="09765ae0ff19c7d769a3c20e158eba3b9cd279429b02e498b1e911d16f82e2c0"
assert sha(converted)=="23d4b05ce7e9715bdb4396823d68bc886e8a958fa9f6266c0f7132b78098b521"
work.mkdir(parents=True,exist_ok=True)
with zipfile.ZipFile(checkpoint) as z:
    for name in ("model.ckpt-569400.data-00000-of-00001","model.ckpt-569400.index"):
        (work/name).write_bytes(z.read(name))
reader=tf.train.load_checkpoint(str(work/"model.ckpt-569400"))
def w(name):
    a=reader.get_tensor(name)
    assert np.isfinite(a).all(),name
    return a.astype(np.float32)
def acoustic(spec,scope):
    x=tf.convert_to_tensor(spec[None,:,:,None],tf.float32)
    for i in range(3):
        name=f"{scope}/conv{i}"
        x=tf.nn.conv2d(x,w(name+"/weights"),strides=1,padding="SAME")
        bn=name+"/BatchNorm/"
        x=tf.nn.batch_normalization(x,w(bn+"moving_mean"),w(bn+"moving_variance"),w(bn+"beta"),None,0.001)
        x=tf.nn.relu(x)
        if i: x=tf.nn.max_pool2d(x,ksize=[1,2],strides=[1,2],padding="VALID")
    x=np.asarray(x).reshape(spec.shape[0],1984)
    return np.maximum(x@w(scope+"/fc_end/weights")+w(scope+"/fc_end/biases"),0)
def sigmoid(x):
    return 1/(1+np.exp(-np.clip(x,-80,80)))
def lstm(x,direction):
    name="onsets/lstm/stack_bidirectional_rnn/cell_0/bidirectional_rnn/"+direction+"/basic_lstm_cell/"
    kernel,bias=w(name+"kernel"),w(name+"bias")
    h=np.zeros(64,np.float32);c=h.copy();out=np.zeros((len(x),64),np.float32)
    for i in (range(len(x)) if direction=="fw" else range(len(x)-1,-1,-1)):
        gate=np.concatenate((x[i],h))@kernel+bias
        ing,j,fg,og=np.split(gate,4)
        c=c*sigmoid(fg+1)+sigmoid(ing)*np.tanh(j)
        h=np.tanh(c)*sigmoid(og)
        out[i]=h
    return out
model=onnx.load(str(converted),load_external_data=False)
assert not any(v.data_location==onnx.TensorProto.EXTERNAL for v in model.graph.initializer)
assert not any(n.domain not in ("","ai.onnx") for n in model.graph.node)
onnx.checker.check_model(model)
opt=ort.SessionOptions();opt.intra_op_num_threads=2
session=ort.InferenceSession(str(converted),sess_options=opt,providers=["CPUExecutionProvider"])
assert [v.name for v in session.get_inputs()]==["waveform"]
# Compare deterministic non-periodic waveforms and absolute onset/velocity output values.
keys=np.array([36,38,48,42,51,53,49,75])-21
rng=np.random.default_rng(20261222)
for samples in (44100,88200):
    wave=np.zeros(samples,np.float32)
    for j in (1500,10121,22050,30900):
        n=min(900,samples-j)
        if n>0: wave[j:j+n]+=rng.normal(0,0.25,n).astype(np.float32)*np.exp(-np.arange(n)/150)
    spec=librosa.power_to_db(librosa.feature.melspectrogram(y=wave,sr=44100,n_fft=2048,
        hop_length=441,fmin=30,n_mels=250,htk=True,pad_mode="reflect",norm="slaney")).T
    on=acoustic(spec,"onsets")
    both=np.concatenate([lstm(on,"fw"),lstm(on,"bw")],axis=-1)
    expected_on=sigmoid(both@w("onsets/onset_logits/weights")+w("onsets/onset_logits/biases"))[:,keys]
    vel=acoustic(spec,"velocity")
    expected_vel=(vel@w("velocity/onset_velocities/weights")+w("velocity/onset_velocities/biases"))[:,keys]
    actual_on,actual_vel=session.run(["onset_probs","velocity"],{"waveform":wave[None,:]})
    assert actual_on.shape==actual_vel.shape==(1,samples//441+1,8)
    for label,actual,expected in (("onset",actual_on[0],expected_on),("velocity",actual_vel[0],expected_vel)):
        error=float(np.max(np.abs(actual-expected)))
        print(label,samples,"max abs difference",error,flush=True)
        assert error<=1e-3, f"{label} differs from original checkpoint"
print("EGMD_ONNX_CHECKPOINT_PARITY PASS")
