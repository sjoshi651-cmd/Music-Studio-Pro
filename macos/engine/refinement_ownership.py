"""Keep unrelated refinements when a parent is reprocessed."""
from specialist import parent_for, output_name, TARGETS
from roformer import SW_STEMS, require

def parent_name(name):
    if name in SW_STEMS:return name
    if name.endswith("_residual") and name[:-9] in SW_STEMS:return name[:-9]
    if name in ("kick","snare","toms","hh","hi-hat","hihat","cymbals","ride","crash"):return "drums"
    for t in sorted(TARGETS):
        if output_name(t)==name:return parent_for(t)
    raise ValueError("Unknown active stem: "+name)

def merge_active(previous,new,parents):
    require(set(parents)<=set(SW_STEMS),"Invalid refinement parents")
    kept={k:v for k,v in previous.items() if parent_name(k) not in parents}
    changed={k:v for k,v in new.items() if parent_name(k) in parents}
    require(not(set(kept)&set(changed)),"Refinement name conflict")
    return dict(kept,**changed)
