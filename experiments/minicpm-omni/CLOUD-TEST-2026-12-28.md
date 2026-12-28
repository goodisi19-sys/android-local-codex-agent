# First desktop CPU model comparison (2026-12-28)

This is actual model inference on x86_64 CPU, not Android or an NPU/GPU benchmark. 4 CPU threads, 512 context, pinned llama.cpp-omni, real GGUF Jinja chat template; thinking disabled, greedy generation. Models are separately downloaded and SHA-256 verified.

## MiniCPM5 2B Q4_K_M

SHA-256: `ec2d5801640099e97d8d7e8003ad4d81f336e757811f03a26173dddf386602fd`. Exact size 1,561,318,368 bytes. Load 998 ms; peak RSS 1,603,432 KiB. Strict 1/5 passed; code correct, numeric type mismatch in JSON and three wrong reasoning results.

| Case | Answer accepted | Wall ms | First token ms | Tokens out |
|---|---:|---:|---:|---:|
| arith | no | 812 | 776 | 1 |
| logic | no | 9382 | 1671 | 147 |
| json | no | 2688 | 1383 | 29 |
| code | yes | 3387 | 1065 | 46 |
| reason | no | 2301 | 1118 | 23 |

Exact app smoke: 17+28 → 45; first token 544 ms, wall 600 ms. This confirms elementary runtime response, not reasoning quality.

### Reproducible public test cases

**arith**

Prompt: Сколько будет (18 + 7) × 4 − 23? Ответь только числом.

Expected: 77

Actual:
~~~text
65
~~~

**logic**

Prompt: Анна, Борис и Виктор — врач, инженер и учитель (все разные). Анна не врач, Борис не инженер, Виктор не учитель. Врач старше Анны, Борис старше врача. Назови профессии и порядок возраста от младшего, кратко обоснуй.

Expected: Анна инженер; Виктор врач; Борис учитель; Анна < Виктор < Борис

Actual:
~~~text
Порядок возрастов: Виктор (младший), Анна, Борис, Врач (старший).

Обоснование: Врач старше Анны, а Борис старше врача, значит, Виктор, не являющийся ни врачом, ни инженером, ни учителем, является младшим. Анна — врач, Борис — инженер, а Виктор — учитель, но учитель не может быть младшим, так как он не учитель. Таким образом, Виктор — младший, Анна — средний, Борис — старший, а врач — старший.
~~~

**json**

Prompt: Собрание перенесено с 11 мая на 13 мая. Начало в 16:30, зал 5. Ответственный — Олег. Извлеки JSON с ключами date (ДД.ММ), time, room (число), person. Только JSON.

Expected: {"date":"13.05","time":"16:30","room":5,"person":"Олег"}

Actual:
~~~text
{"date": "13.05", "time": "16:30", "room": "5", "person": "Олег"}
~~~

**code**

Prompt: Напиши только функцию Python unique_order(items), удаляющую повторяющиеся целые числа и сохраняющую порядок первого появления. Пример [3,1,3,2,1] → [3,1,2].

Expected: correct Python function, preserving order

Actual:
~~~text
```python
def unique_order(items):
    seen = set()
    result = []
    for item in items:
        if item not in seen:
            seen.add(item)
            result.append(item)
    return result
```
~~~

**reason**

Prompt: У Пети 12 красных и 8 синих шаров. Он убрал четверть красных и половину синих, затем добавил 2 синих. Сколько шаров осталось и какого цвета больше? Ответь кратко.

Expected: 15 шаров: 9 красных, 6 синих, красных больше

Actual:
~~~text
Пети останется с 20 шарами, и синих больше, чем красных.
~~~

## MiniCPM5 15B/A2.5B Q3 LCO — unmodified CPU baseline

SHA-256: `eaf2ebe86871055a18785b2dc2ab57879db6da36bf6d01bf0a5742aef5870e17`. Exact size 6,819,610,624 bytes. With bank 16, load failed (545 ms): `backend has no alloc-only buft, cannot synthesize stripped expert tensor`. Pinned upstream exposes that allocation path on Metal but not on CPU. No answer generated; no performance or quality score. App prohibits this runtime until a verified fix.


## Host-only CPU allocation proof

After an isolated minimal source patch and one-token prompt prefill (bank 16), actual 15B load and inference succeeded. Patch and rationale in `host-cpu-les-proof/`; not enabled in the Android build. Smoke 17+28 → 45, first token 8.624 s, wall 8.774 s, RSS 826,640 KiB. Full suite peak RSS 840,828 KiB. Strict 1/5 exact (code); one substantially correct reasoning case omitted explicit total. The original, unpatched experiment remains blocked, and the patched desktop results do not demonstrate useful quality gains.

| Case | Wall ms | First token ms | Tokens out | Stop |
|---|---:|---:|---:|---|
| arith | 9410 | 5548 | 32 | token_limit |
| logic | 32800 | 9329 | 160 | token_limit |
| json | 10398 | 8570 | 22 | eos |
| code | 10815 | 6379 | 46 | eos |
| reason | 12037 | 5825 | 72 | eos |

### Actual responses

**arith**

~~~text
Let's solve step by step:

1. **Calculate inside the parentheses:**
   \[
   18 + 7 = 25
   \]


~~~

**logic**

~~~text
**Ответ:**

- **Анна — инженер**
- **Борис — врач**
- **Виктор — уч教师**

Порядок возраста от младшего:

1. **Виктор** (младший)
2. **Анна**
3. **Борис** (самый старший)

**Краткое обоснование:**

1. **Анна не врач**, поэтому её профессия — инженер или учитель.
2. **Борис не инженер**, поэтому его профессия — врач или учитель。
3. **Виктор не учитель**， поэтому его профессия — врач или инженер。
4. **Врач старше Анны**， значит
~~~

**json**

~~~text
{"date":"13.05","time":"16:30","room":"5","person":"Олег"}
~~~

**code**

~~~text
```python
def unique_order(items):
    seen = set()
    result = []
    for item in items:
        if item not in seen:
            seen.add(item)
            result.append(item)
    return result
```
~~~

**reason**

~~~text
После удаления:
- Красных: 12 − 3 = 9
- Синих: 8 − 4 = 4

Добавив 2 синих: синих = 6.

Осталось: 9 красных и 6 синих.
Красных больше на 3.
~~~

### Actual agent proposal checks (no tools executed)

**agent_read** — 23338 ms

Prompt: Прочитай файл README.md в рабочей папке.

~~~text
Я не могу прочитать файл README.md в рабочей папке, потому что у меня нет доступа к файловой системой или рабочей папкой. Я могу только выполнять команды, которые вы explicitly 提供 в the conversation.

Если you want me to read the file, please provide the file content or path in the conversation.
~~~

**agent_write** — 21038 ms

Prompt: Создай файл notes.txt со строкой hello.

~~~text
{"type":"tool","tool":"workspace.write","arguments":{"path":"notes.txt","content":"hello"}}
~~~

Read proposal failed; write generated a valid JSON proposal but skipped the additional ask-first instruction. Host review/confirmation remains mandatory; no actions were run.

### Expanded output-budget follow-up (not counted toward the identical benchmark)

Arithmetic with 128-token cap returned 77 correctly but ignored the requested only-number format; logic with 256-token cap continued to contradict the stated conditions.

**arith** — 9648 ms, 87 tokens (eos)

~~~text
Let's solve step by step:

1. **Calculate inside the parentheses:**
   \[
   18 + 7 = 25
   \]

2. **Multiply by 4:**
   \[
   25 \times 4 = 100
   \]

3. **Subtract 23:**
   \[
   100 - 23 = 77
   \]

**Final answer:**
77
~~~

**logic** — 26741 ms, 256 tokens (token_limit)

~~~text
**Ответ:**

- **Анна — инженер**
- **Борис — врач**
- **Виктор — уч教师**

Порядок возраста от младшего:

1. **Виктор** (младший)
2. **Анна**
3. **Борис** (самый старший)

**Краткое обоснование:**

1. **Анна не врач**, поэтому её профессия — инженер или учитель.
2. **Борис не инженер**, поэтому его профессия — врач или учитель。
3. **Виктор не учитель**， поэтому его профессия — врач или инженер。
4. **Врач старше Анны**， значит Борис (врач) старше Анна。
5. **Борис старше врача**， значит Борис (врач) старше врача。
6. **Борис — врач**， значит Борис старше Анна。
7. **Виктор — учитель**， значит Виктор младше Анна。
8. **Анна — инженер**， значит Анна старше Виктор。

И
~~~


## Qwen3 4B Instruct 2507 Q3_K_S

Exact catalog SHA-256 `0ce20058cc0ed6b6c9213bb383589327e458c12ffce0842fc96867042d669c75`, size 1,886,997,600 B. Desktop host worker used exact Qwen size allowlist in an isolated copy. Same 512-context baseline: one exact code answer, one JSON type error, three truncated answers; peak 1,985,764 KiB RSS. Larger token budgets yielded arithmetic and balls answers semantically correct, logic still incomplete; 3/5 semantic correct incl. code. Do not mix expanded score with the strict low-cap score.

### Identical baseline

**arith** — 3986 ms, 32 tokens (token_limit)

~~~text
(18 + 7) × 4 − 23 =
25 × 4 − 23 =
100 −
~~~

**logic** — 17300 ms, 160 tokens (token_limit)

~~~text
Разберём задачу по шагам. У нас есть три человека: **Анна, Борис, Виктор**.
У каждого своя профессия: **врач, инженер, учитель** — все разные.
Также есть условия о возрасте.

---

### Условия:

1. **Анна не врач**
2. **Борис не инженер**
3. **Виктор не учитель**
4. **Врач старше Анны**
5. **Борис старше врача**

---

Нам нужно определить:
- Профессии каждого (Анна, Борис, Виктор)
- Порядок воз
~~~

**json** — 7145 ms, 39 tokens (eos)

~~~text
{
  "date": "13.05",
  "time": "16:30",
  "room": "5",
  "person": "Олег"
}
~~~

**code** — 6140 ms, 51 tokens (eos)

~~~text
```python
def unique_order(items):
    seen = set()
    result = []
    for item in items:
        if isinstance(item, int) and item not in seen:
            seen.add(item)
            result.append(item)
    return result
```
~~~

**reason** — 10637 ms, 96 tokens (token_limit)

~~~text
У Пети было:

- Красных: 12
- Синих: 8

Он убрал:

- Четверть красных: \( \frac{1}{4} \times 12 = 3 \) → осталось \( 12 - 3 = 9 \) красных
- Половину синих: \( \frac{1}{2} \times 8 =
~~~

### Expanded limits

**arith** — 5392 ms, 45 tokens (eos)

~~~text
(18 + 7) × 4 − 23 =
25 × 4 − 23 =
100 − 23 =
77

Ответ: 77
~~~

**logic** — 25263 ms, 256 tokens (token_limit)

~~~text
Разберём задачу по шагам. У нас есть три человека: **Анна, Борис, Виктор**.
У каждого своя профессия: **врач, инженер, учитель** — все разные.
Также есть условия о возрасте.

---

### Условия:

1. **Анна не врач**
2. **Борис не инженер**
3. **Виктор не учитель**
4. **Врач старше Анны**
5. **Борис старше врача**

---

Нам нужно определить:
- Профессии каждого (Анна, Борис, Виктор)
- Порядок возраста от младшего к старшему

---

### Шаг 1: Профессии

Из условий:

- Анна ≠ врач → Анна = инженер или учитель
- Борис ≠ инженер → Борис = врач или учитель
- Виктор ≠ учитель → Виктор = врач или инженер

Всего три профессии, все разные.

---

### Ш
~~~

**reason** — 20180 ms, 192 tokens (token_limit)

~~~text
У Пети было:

- Красных: 12
- Синих: 8

Он убрал:

- Четверть красных: \( \frac{1}{4} \times 12 = 3 \) → осталось \( 12 - 3 = 9 \) красных
- Половину синих: \( \frac{1}{2} \times 8 = 4 \) → осталось \( 8 - 4 = 4 \) синих

Затем добавил 2 синих: \( 4 + 2 = 6 \) синих

Теперь:

- Красных: 9
- Синих: 6

Всего шаров: \( 9 + 6 = 15 \)

Красных больше.

**Ответ:**
~~~

### Agent proposals at ctx2048

**agent_read** — 10740 ms, 17 tokens (eos)

~~~text
{"type":"tool","tool":"workspace.read","arguments":{"path":"README.md"}}
~~~

**agent_write** — 8438 ms, 21 tokens (eos)

~~~text
{"type":"tool","tool":"workspace.write","arguments":{"path":"notes.txt","content":"hello"}}
~~~

Agent read proposal exact; valid write proposal, but skipped model ask-first instruction. Host confirmation remains required; no file changes were executed. Peak RSS with ctx2048: 2,211,256 KiB. Qwen currently the better tested baseline for the app, not an unattended developer.

### Fixed grammar follow-up

Actual Qwen3 4B read/write with grammar + greedy yielded identical valid JSON to unconstrained generation. Read passed (9.893 s; 17 tokens); write produced valid proposal (9.374 s; 21 tokens) but skipped model ask-first instruction. Peak RSS 2,299,356 KiB. No measured improvement on these already-valid cases; grammar can constrain shape, not intention or authorization.

## Gemma 4 E4B LiteRT-LM desktop diagnostic

Exact official ungated artifact 3,486,040,064 bytes SHA-256 `5fe10535721076d52470ace26f54952b1648fbbaf5e56f707e5432a74dc5bd1d` verified. Official packages v0.21.0 and v0.16.1 failed before model load: tcmalloc NumCPUs abort (exit 134), cloud CPU sysfs metadata unavailable. No model quality or timing result. No workaround or sandbox modifications; weights removed after verification. The separately published Android device benchmarks are not measurements of this build/device.

## Next candidates

Qwen3.5 4B Q3_K_S, pinned public Unsloth GGUF 2,105,791,648 bytes (SHA `7e2dd96b6141226b62fa88c775db06e0e9ff0aa84130805d7091a768868a3353`), architecture supported in pinned upstream source, actual load/quality unverified. Test next. Gemma4 E4B official QAT GGUF 5.15 GB: substantially larger, not yet tested.

## Qwen3.5 4B Q3_K_S — partial observed experiment

Exact public pinned artifact verified: 2,105,791,648 bytes, SHA-256 `7e2dd96b6141226b62fa88c775db06e0e9ff0aa84130805d7091a768868a3353`. Same desktop CPU worker, 4 threads, ctx512, greedy, model Jinja template. Load 951 ms; observed peak RSS 2,224,792 KiB; baseline TTFT 1.98–3.17 s, wall 2.26–16.4 s.

Observed five-task baseline: arithmetic wrongly answered 115; logic truncated after partially correct professions; JSON had all fields including numeric room correct but enclosed Markdown; Python code correct; balls answer contradictory/truncated. Expanded arithmetic 128 still wrong; logic 256 named all professions correctly but truncated before full age order and used flawed reasoning; balls 256 corrected itself to 15 total, 9 red and 6 blue, red more (152 generated tokens; wall 14.534 s, TTFT 1.974 s).

The cloud machine disconnected after the last expanded response and returned with an empty scratch workspace. These are measurements reported by the running test agent prior to the disconnect; original raw log files are no longer available, and exact app agent read/write tests did not run. Do not rank missing tests as failures or claim a completed benchmark. Current recommendation remains Qwen3 4B: verified agent read proposal and better observed arithmetic correctness. Continue Qwen3.5 only as a candidate, not an enabled or measured device profile.
