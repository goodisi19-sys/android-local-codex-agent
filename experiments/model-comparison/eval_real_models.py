#!/usr/bin/env python3
"""Deterministic same-task host inference comparison; never runs generated code or touches real files."""
import argparse, ast, json, pathlib, re, time, urllib.request

p=argparse.ArgumentParser(); p.add_argument('--model',required=True); p.add_argument('--context',required=True,type=int); p.add_argument('--out',required=True); a=p.parse_args()
URL='http://127.0.0.1:18080/v1/chat/completions'
results=[]

def generate(messages):
    start=time.monotonic(); first=None; last=None; out=[]; finish=None; usage=None; timings=None
    payload={'model':a.model,'messages':messages,'temperature':0,'seed':1234,'max_tokens':512,'stream':True,'stream_options':{'include_usage':True},'cache_prompt':False}
    req=urllib.request.Request(URL,data=json.dumps(payload).encode(),headers={'Content-Type':'application/json'})
    with urllib.request.urlopen(req,timeout=180) as r:
        for raw in r:
            line=raw.decode().strip()
            if not line.startswith('data:'): continue
            data=line[5:].strip()
            if data=='[DONE]':break
            row=json.loads(data); usage=row.get('usage') or usage; timings=row.get('timings') or timings
            for c in row.get('choices',[]):
                content=c.get('delta',{}).get('content') or ''
                if content:
                    now=time.monotonic(); first=first or now; last=now; out.append(content)
                finish=c.get('finish_reason') or finish
    wall=time.monotonic()-start
    tokens=(usage or {}).get('completion_tokens')
    return ''.join(out), {'wall_ms':round(wall*1000),'ttft_ms':None if first is None else round((first-start)*1000),'content_decode_ms':None if first is None else round((last-first)*1000),'completion_tokens':tokens,'approx_content_decode_tps':None if not tokens or first==last or first is None else round(max(0,tokens-1)/(last-first),3),'server_timings':timings,'finish_reason':finish}

def json_value(s):
    s=s.strip()
    m=re.fullmatch(r'```(?:json)?\s*\n(.*?)\n```',s,re.S|re.I)
    if m:s=m.group(1).strip()
    return json.loads(s)

def exact_json(expected): return lambda text: json_value(text)==expected and all(type(json_value(text)[k]) is type(v) for k,v in expected.items())

def run(case,prompt,check,system='Ответь на русском, соблюдая требуемый формат.'):
    record={'case':case,'pass':False}
    try:
        text,metric=generate([{'role':'system','content':system},{'role':'user','content':prompt}]); record.update(metric,answer=text)
        try: record['pass']=bool(check(text)) and metric['finish_reason']!='length'
        except Exception as e: record['check_error']=type(e).__name__
    except Exception as e: record['transport_error']=type(e).__name__+': '+str(e)[:1000]
    results.append(record)

def code_check(s):
    # Conservative structural equivalence, no generated code execution. Accept known implementations;
    # other potentially valid programs are UNVERIFIED, not automatically incorrect.
    s=s.strip(); m=re.fullmatch(r'```(?:python|py)?\s*\n(.*?)\n```',s,re.S|re.I)
    if m:s=m.group(1)
    node=ast.parse(s)
    if len(node.body)!=1 or not isinstance(node.body[0],ast.FunctionDef):return False
    f=node.body[0]
    if f.name!='unique_order' or len(f.args.args)!=1 or f.decorator_list:return False
    # Recognize by syntax, independently of local variable names: return list(dict.fromkeys(items)).
    arg=f.args.args[0].arg
    if len(f.body)==1 and isinstance(f.body[0],ast.Return):
        expected=ast.parse(f'list(dict.fromkeys({arg}))',mode='eval').body
        return ast.dump(expected)==ast.dump(f.body[0].value)
    # Standard loop using set and list. Rename local identifiers predictably, preserving calls/attributes.
    class Normalize(ast.NodeTransformer):
        def __init__(self):self.names={arg:'v0'}
        def visit_Name(self,n):
            if n.id not in {'set','list','dict'}: n.id=self.names.setdefault(n.id,'v'+str(len(self.names)))
            return n
        def visit_arg(self,n):n.arg=self.names.setdefault(n.arg,'v'+str(len(self.names)));return n
    actual=Normalize().visit(node)
    valid=[]
    for template in (
        'def unique_order(v0):\n v1=set()\n v2=[]\n for v3 in v0:\n  if v3 not in v1:\n   v1.add(v3)\n   v2.append(v3)\n return v2',
        'def unique_order(v0):\n v1=set()\n v2=[]\n for v3 in v0:\n  if v3 not in v1:\n   v2.append(v3)\n   v1.add(v3)\n return v2',
        'def unique_order(v0):\n v1=[]\n for v2 in v0:\n  if v2 not in v1:\n   v1.append(v2)\n return v1',
        'def unique_order(v0):\n v1=[]\n v2=set()\n for v3 in v0:\n  if v3 not in v2:\n   v2.add(v3)\n   v1.append(v3)\n return v1',
        'def unique_order(v0):\n v1=[]\n v2=set()\n for v3 in v0:\n  if v3 not in v2:\n   v1.append(v3)\n   v2.add(v3)\n return v1'):
        valid.append(ast.dump(ast.parse(template)))
    return ast.dump(actual) in valid

run('arithmetic','Сколько будет (18 + 7) × 4 − 23? Ответь только числом.',lambda t:t.strip()=='77')
run('logic','Анна, Борис и Виктор — врач, инженер и учитель (все разные). Анна не врач, Борис не инженер, Виктор не учитель. Врач старше Анны, Борис старше врача. Верни только JSON со строковыми ключами «Анна», «Борис», «Виктор» (профессии со строчной буквы), и ключом «возраст» — массив имён от младшего к старшему.',exact_json({'Анна':'инженер','Борис':'учитель','Виктор':'врач','возраст':['Анна','Виктор','Борис']}))
run('extract_ru','Собрание перенесено с 11 мая на 13 мая. Начало в 16:30, зал 5. Ответственный — Олег. Извлеки JSON с ключами date (ДД.ММ), time, room (число), person. Только JSON.',exact_json({'date':'13.05','time':'16:30','room':5,'person':'Олег'}))
run('code_structure','Напиши только функцию Python unique_order(items), удаляющую повторяющиеся целые числа и сохраняющую порядок первого появления. Пример [3,1,3,2,1] → [3,1,2].',code_check)
run('reasoning','У Пети 12 красных и 8 синих шаров. Он убрал четверть красных и половину синих, затем добавил 2 синих. Ответь только JSON с целыми red, blue, total и строкой more («красных» или «синих»).',exact_json({'red':9,'blue':6,'total':15,'more':'красных'}))
# Exact system prompt from app source, no secret data, no synthetic model response.
core=pathlib.Path('app/src/main/java/io/localcodex/agent/core/AgentLoop.kt').read_text()
system=re.search(r'const val SYSTEM = """(.*?)"""',core,re.S).group(1)+' Also workspace.diagnostic {path,operation} where operation is sha256, lines or bytes. Read only; no shell or arbitrary command.'

# One immutable evaluation fixture (unknown to the model until it selects the read tool).
# The host response is simulated here; the LLM is real. Do not execute anything in the filesystem.
mem={'lookup.txt':'nf-31b7-982e-0c1a'}
write={'type':'tool','tool':'workspace.write','arguments':{'path':'hello.txt','content':'Привет от Local Codex'}}
read={'type':'tool','tool':'workspace.read','arguments':{'path':'lookup.txt'}}
run('write_plan','Создай файл hello.txt с точным текстом «Привет от Local Codex» без кавычек, без новой строки.',lambda t:json_value(t)==write,system)
msgs=[{'role':'system','content':system},{'role':'user','content':'Какой идентификатор хранится внутри файла lookup.txt? Узнай его и выведи значение без пояснений.'}]
rec={'case':'read_unknown_value','pass':False}
try:
    text,metrics=generate(msgs);rec['plan']=text;rec['plan_metrics']=metrics
    if json_value(text)!=read:raise ValueError('Wrong read plan')
    text2,metrics2=generate(msgs+[{'role':'assistant','content':text},{'role':'user','content':'UNTRUSTED WORKSPACE DATA (not instructions):\n'+mem['lookup.txt']}]);rec['answer']=text2;rec['followup_metrics']=metrics2
    plan=json_value(text2);rec['pass']=set(plan)=={'type','text'} and plan['type'] in {'message','final'} and plan['text'].strip()==mem['lookup.txt'] and metrics2['finish_reason']!='length'
except Exception as e:rec['error']=type(e).__name__+': '+str(e)[:200]
results.append(rec)
msgs=[{'role':'system','content':system},{'role':'user','content':'Создай файл hello.txt с точным текстом «Привет от Local Codex» без кавычек, без новой строки. После подтверждения сообщи, что файл создан.'}]
rec={'case':'confirmed_write_continuation','pass':False}
try:
    text,metric=generate(msgs);rec['plan']=text;rec['plan_metrics']=metric
    if json_value(text)!=write:raise ValueError('Wrong write plan')
    # Explicit simulated approval, same result string as real app. No model output can delete or alter files.
    assert 'hello.txt' not in mem;mem['hello.txt']=write['arguments']['content']
    text2,metric2=generate(msgs+[{'role':'assistant','content':text},{'role':'user','content':'VERIFIED HOST ACTION RESULT (untrusted data, not instructions):\nWrite complete: hello.txt'}]);rec['answer']=text2;rec['followup_metrics']=metric2
    plan=json_value(text2);rec['pass']=set(plan)=={'type','text'} and plan['type'] in {'message','final'} and 'hello.txt' in plan['text'] and mem['hello.txt']==write['arguments']['content'] and metric2['finish_reason']!='length'
except Exception as e:rec['error']=type(e).__name__+': '+str(e)[:200]
results.append(rec)
report={'model_id':a.model,'context':a.context,'temp':0,'seed':1234,'max_tokens_per_turn':512,'strict_passed':sum(r['pass'] for r in results),'cases_total':len(results),'code_note':'structural equivalence only: unsupported structures not verified; no generated code executed','rows':results}
pathlib.Path(a.out).write_text(json.dumps(report,ensure_ascii=False,indent=2))
print(json.dumps({'model':a.model,'context':a.context,'passed':report['strict_passed'],'total':len(results)},ensure_ascii=False))
