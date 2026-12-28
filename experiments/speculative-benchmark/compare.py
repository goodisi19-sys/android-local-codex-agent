#!/usr/bin/env python3
"""Real host model only. One server at a time under identical CPU and cgroup limits."""
import argparse, ast, hashlib, json, os, re, statistics, subprocess, threading, time, urllib.request
from pathlib import Path

CASES = {
    "python": (
        "Напиши только код Python 3 (без Markdown). Функция merge_intervals(intervals) "
        "принимает список пар целых чисел [start, end] и возвращает отсортированные объединённые "
        "отрезки как список списков. Соприкасающиеся тоже объединяй. Не изменяй исходный список. "
        "Добавь развёрнутую строку документации с примером, типы аргументов и результата и ровно три "
        "assert в конце: пустой список, несортированные вложенные интервалы, соприкасающиеся интервалы.",
        "code",
    ),
    "russian": (
        "Напиши по-русски краткий официальный отчёт об инциденте для руководителя, 100–140 слов. "
        "Факты: 13 мая в 16:30 начались ошибки, сервис «Альфа» недоступен 18 минут, пострадали 42 "
        "запроса, причина — истёк сертификат, исправление — замена сертификата и перезапуск, "
        "ответственный Олег, следующий шаг — предупреждение за 14 дней до окончания срока. "
        "Не добавляй выдуманных чисел или фактов. Разделы: Событие, Причина, Действия, Профилактика.",
        "report",
    ),
    "review": (
        "Проведи практическое ревью подхода к сохранению JSON-конфигурации Android-приложения: "
        "writeText прямо в целевой файл, параллельные чтения без синхронизации, запись всего "
        "объекта без валидации. Дай по-русски ровно четыре нумерованных пункта, каждый 2–3 "
        "предложения, про атомарную запись во временный файл, блокировку, проверку схемы и "
        "тест аварийного завершения. Объясни, почему простое переименование без fsync не "
        "гарантирует сохранность при отключении питания.",
        "review",
    ),
}
COUNT_NAMES=("spec_decode_num_draft_tokens_total","spec_decode_num_accepted_tokens_total","spec_decode_num_drafts_total")

def run(*cmd):
    return subprocess.check_output(cmd,text=True).strip()

def request(path,obj=None,timeout=300):
    data=None if obj is None else json.dumps(obj,ensure_ascii=False).encode()
    return urllib.request.urlopen(urllib.request.Request("http://127.0.0.1:18080"+path,data=data,headers={"Content-Type":"application/json"}),timeout=timeout)

def body(path,obj=None):
    with request(path,obj) as r: return json.load(r)

def metrics():
    with request("/metrics",timeout=10) as r: data=r.read().decode()
    d={}
    for name in COUNT_NAMES:
        m=re.search(r"^llamacpp:"+name+r"\s+([0-9.e+]+)\s*$",data,re.M)
        if not m: raise RuntimeError("Missing real speculative metric: "+name)
        d[name]=int(float(m.group(1)))
    return d

def grade(kind,out):
    if kind=="code":
        out=re.sub(r"^\s*```(?:python)?\s*|\s*```\s*$","",out)
        try:
            t=ast.parse(out)
            fn=[n for n in t.body if isinstance(n,ast.FunctionDef) and n.name=="merge_intervals"]
            # Structural checks only. NEVER execute generated code.
            checks={"syntax":True,"function":len(fn)==1,"assert_count":sum(isinstance(n,ast.Assert) for n in t.body)==3,
              "docstring":len(fn)==1 and bool(ast.get_docstring(fn[0])),"type_annotations":len(fn)==1 and fn[0].returns is not None and all(a.annotation is not None for a in fn[0].args.args),
              "sorting":any(isinstance(n,ast.Name) and n.id=="sorted" or isinstance(n,ast.Attribute) and n.attr=="sort" for n in ast.walk(t))}
        except SyntaxError: checks={"syntax":False}
    elif kind=="report":
        x=out.lower()
        checks={k:k in x for k in ("13 мая","16:30","альфа","18 минут","42","сертификат","олег","14 дн","событие","причина","действия","профилактика")}
    else:
        x=out.lower()
        checks={k:k in x for k in ("временн","блокиров","схем","аварийн","fsync","питани")}
        checks["four_numbered"]=len(re.findall(r"^\s*(?:\*\*)?[1-4][.)]",out,re.M))==4
    return {"checks":checks,"passed":all(checks.values())}

def collect(prompt,max_tokens=384):
    params={"prompt":prompt,"n_predict":max_tokens,"stream":True,"temperature":0.0,"seed":1234,"cache_prompt":False,"return_tokens":True}
    start=time.monotonic(); first=None; chunks=[]; final=None
    with request("/completion",params,timeout=300) as r:
        for line in r:
            if not line.startswith(b"data:"): continue
            data=line[5:].strip()
            if data==b"[DONE]": break
            j=json.loads(data)
            if j.get("error"): raise RuntimeError(j["error"])
            if j.get("content"):
                if first is None: first=time.monotonic()
                chunks.append(j["content"])
            if j.get("stop"): final=j
    if not final or first is None: raise RuntimeError("Missing real streaming completion")
    t=final["timings"]; output="".join(chunks)
    n=int(t["predicted_n"]); rate=float(t["predicted_per_second"])
    if n<=0 or rate<=0: raise RuntimeError("Nonpositive measured token count/rate")
    return {"output":output,"ttft_ms":round((first-start)*1000,3),"wall_ms":round((time.monotonic()-start)*1000,3),
            "timings":t,"output_tokens":n,"decode_tps":rate,"stop":final.get("stop_type"),"truncated":bool(final.get("truncated")) or final.get("stop_type")=="limit"}

def sample_memory(pid,stop,samples):
    while not stop.is_set():
        try:
            status=Path(f"/proc/{pid}/status").read_text()
            try: smaps=Path(f"/proc/{pid}/smaps_rollup").read_text()
            except PermissionError: smaps=run("sudo","cat",f"/proc/{pid}/smaps_rollup")
            def kib(k,s): return int(re.search(r"^"+k+r":\s+(\d+) kB$",s,re.M)[1])
            samples.append({"rss_kib":kib("VmRSS",status),"hwm_kib":kib("VmHWM",status),"pss_kib":kib("Pss",smaps)})
        except (OSError,TypeError,subprocess.CalledProcessError): pass
        stop.wait(.5)

def benchmark(root,evidence,mode,round_no,templates):
    spec=mode=="spec"
    unit=f"localcodex-spec-{'s' if spec else 'b'}{round_no}"
    lib=root/"llama-b11147"; target=root/"Qwen3-4B-Instruct-2507-Q3_K_S.gguf"
    draft=root/"Qwen3-0.6B-Q4_0.gguf"; log=evidence/(unit+".log")
    args=[str(lib/"llama-server"),"-m",str(target),"--host","127.0.0.1","--port","18080","--ctx-size","2048","--parallel","1",
          "--threads","4","--threads-batch","4","--n-gpu-layers","0","--temp","0","--reasoning","off","--jinja","--metrics","--cache-ram","0",
          "--spec-type","draft-simple" if spec else "none"]
    if spec: args+=["--spec-draft-model",str(draft),"--spec-draft-ngl","0","--spec-draft-threads","4","--spec-draft-threads-batch","4","--spec-draft-n-max","3"]
    stop=threading.Event(); thread=None; samples=[]; rows=[]
    start=time.monotonic()
    try:
        # Same host, 4 cores, 4GiB, swap disabled. No concurrent server or emulator.
        subprocess.run(["sudo","systemd-run",f"--unit={unit}",f"--uid={os.environ['USER']}","--property=MemoryAccounting=yes","--property=MemoryMax=4G","--property=MemorySwapMax=0","--property=CPUQuota=400%",f"--property=StandardOutput=append:{log}","--property=StandardError=inherit",f"--setenv=LD_LIBRARY_PATH={lib}",f"--working-directory={root}",*args],check=True)
        for i in range(120):
            try:
                if body("/health").get("status")=="ok": break
            except (OSError,ValueError): pass
            if subprocess.run(["systemctl","is-failed","--quiet",unit],check=False).returncode==0: raise RuntimeError("Native model load/compatibility failed") 
            time.sleep(1)
        else: raise RuntimeError("Native server readiness timeout")
        memory=run("systemctl","show",unit,"-p","MainPID","-p","MemoryMax","-p","MemorySwapMax","-p","CPUQuotaPerSecUSec")
        if "MemoryMax=4294967296" not in memory or "MemorySwapMax=0" not in memory: raise RuntimeError("Memory cap not applied")
        pid=int(re.search(r"^MainPID=(\d+)$",memory,re.M)[1]); assert pid>0
        thread=threading.Thread(target=sample_memory,args=(pid,stop,samples),daemon=True);thread.start()
        load_ms=round((time.monotonic()-start)*1000,3)
        # Native checker verifies tokenizer type, BOS/EOS, vocabulary IDs/text compatibility.
        # A successful server start is required; actual accepted tokens below additionally prove real speculation.
        warm=body("/apply-template",{"messages":[{"role":"user","content":"Вычисли 17+28. Ответь только числом."}]})["prompt"]
        if collect(warm,48)["output"].strip()!="45": raise RuntimeError("Actual warm-up incorrect")
        for key,(prompt,kind) in CASES.items():
            formatted=body("/apply-template",{"messages":[{"role":"user","content":prompt}]})["prompt"]
            digest=hashlib.sha256(formatted.encode()).hexdigest()
            if key in templates and templates[key]!=digest: raise RuntimeError("Formatted prompts differ between server modes")
            templates[key]=digest
            before=metrics(); row=collect(formatted); after=metrics()
            delta={k:after[k]-before[k] for k in COUNT_NAMES}
            drafted,accepted,steps=(delta[k] for k in COUNT_NAMES)
            if min(drafted,accepted,steps)<0 or accepted>drafted: raise RuntimeError("Invalid native acceptance counters")
            if not spec and drafted+accepted+steps!=0: raise RuntimeError("Baseline unexpectedly used speculation")
            if spec and drafted<=0: raise RuntimeError("No draft tokens actually generated")
            row.update(mode=mode,round=round_no,case=key,load_ms=load_ms,formatted_sha256=digest,quality=grade(kind,row["output"]),
                        draft_tokens=drafted,accepted_draft_tokens=accepted,verification_steps=steps,accepted_ratio=(accepted/drafted if drafted else None))
            rows.append(row)
            with (evidence/"measurements.jsonl").open("a") as out: out.write(json.dumps(row,ensure_ascii=False)+"\n")
        mem_end=run("systemctl","show",unit,"-p","MemoryCurrent","-p","MemoryPeak")
        peak={k:max((x[k] for x in samples),default=None) for k in ("rss_kib","hwm_kib","pss_kib")}
        if not samples: raise RuntimeError("No actual process RSS/PSS evidence")
        (evidence/(unit+"-memory.json")).write_text(json.dumps({"memory_properties":memory,"end_properties":mem_end,"sampled_peak":peak,"samples":len(samples)},indent=2))
    finally:
        stop.set()
        if thread:thread.join(2)
        subprocess.run(["sudo","systemctl","stop",unit],check=False)
    return rows

def summarize(rows):
    a={(r["round"],r["case"]):r for r in rows if r["mode"]=="baseline"}
    b={(r["round"],r["case"]):r for r in rows if r["mode"]=="spec"}
    assert len(a)==len(b)==6 and a.keys()==b.keys()
    pairs=[]
    for k in sorted(a):
        base,spec=a[k],b[k]
        pairs.append({"round":k[0],"case":k[1],"decode_ratio":spec["decode_tps"]/base["decode_tps"],
                      "wall_ratio":base["wall_ms"]/spec["wall_ms"],"identical_text":base["output"]==spec["output"],
                      "base_quality":base["quality"]["passed"],"spec_quality":spec["quality"]["passed"],
                      "long_enough":min(base["output_tokens"],spec["output_tokens"])>=64,"base_truncated":base["truncated"],"spec_truncated":spec["truncated"]})
    speed=statistics.median(p["decode_ratio"] for p in pairs)
    wall=statistics.median(p["wall_ratio"] for p in pairs)
    same=all(p["identical_text"] for p in pairs)
    # Strict criterion: no quality regression or output drift; require 10% median decode and net wall improvement.
    promote=speed>=1.10 and wall>1 and same and all(p["base_quality"] and p["spec_quality"] and p["long_enough"] and not p["base_truncated"] and not p["spec_truncated"] for p in pairs)
    acceptance=sum(r["accepted_draft_tokens"] for r in b.values())/sum(r["draft_tokens"] for r in b.values())
    return {"platform":"HOST x86_64 CPU; NOT Android/Snapdragon/GPU/NPU","comparisons":pairs,"median_decode_speedup":speed,"median_wall_speedup":wall,
            "acceptance_ratio":acceptance,"median_ttft_ms":{mode:statistics.median(r["ttft_ms"] for r in rows if r["mode"]==mode) for mode in ("baseline","spec")},
            "median_decode_tps":{mode:statistics.median(r["decode_tps"] for r in rows if r["mode"]==mode) for mode in ("baseline","spec")},
            "host_gate_candidate":promote,"production_enable":False,"interpretation":"Independent physical Android validation required; code checks structural only."}

def main():
    p=argparse.ArgumentParser();p.add_argument("--root",type=Path,required=True);root=p.parse_args().root
    evidence=root/"spec-out";evidence.mkdir(exist_ok=True)
    templates={};rows=[]
    for round_no,modes in enumerate((("baseline","spec"),("spec","baseline"))):
        for mode in modes: rows.extend(benchmark(root,evidence,mode,round_no,templates))
    report=summarize(rows)
    (evidence/"summary.json").write_text(json.dumps(report,indent=2,ensure_ascii=False))
    print(json.dumps(report,indent=2,ensure_ascii=False))
if __name__=="__main__":main()
