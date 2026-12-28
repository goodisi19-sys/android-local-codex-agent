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
