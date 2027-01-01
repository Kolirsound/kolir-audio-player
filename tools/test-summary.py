# Copyright (c) 2026 KOLAB. All rights reserved.
"""Сводка юнит-тестов по JUnit XML всех модулей.

Печатает машиночитаемую строку `KOLIR-TESTS total=N passed=N failed=N skipped=N`,
список упавших тестов (`KOLIR-TEST-FAILED Класс.метод: сообщение`) и,
если задан GITHUB_STEP_SUMMARY, таблицу в сводку прогона Actions.
Код выхода 1, если тестов 0 или есть падения: зелёная сборка без тестов
не должна выглядеть как успех.
"""
import glob
import os
import sys
import xml.etree.ElementTree as ET


def main(root: str) -> int:
    pattern = os.path.join(root, "**", "build", "test-results", "**", "*.xml")
    files = sorted(glob.glob(pattern, recursive=True))
    total = failed = skipped = 0
    per_module: dict[str, list[int]] = {}
    failures: list[str] = []
    for path in files:
        try:
            suite = ET.parse(path).getroot()
        except ET.ParseError as exc:
            failures.append(f"{path}: нечитаемый XML ({exc})")
            continue
        module = os.path.relpath(path, root).split(os.sep)[0]
        stats = per_module.setdefault(module, [0, 0, 0])
        for case in suite.iter("testcase"):
            total += 1
            stats[0] += 1
            problem = case.find("failure")
            if problem is None:
                problem = case.find("error")
            if problem is not None:
                failed += 1
                stats[1] += 1
                message = (problem.get("message") or "").strip().splitlines()
                first = message[0] if message else ""
                failures.append(f"{case.get('classname')}.{case.get('name')}: {first}"[:300])
            elif case.find("skipped") is not None:
                skipped += 1
                stats[2] += 1

    passed = total - failed - skipped
    print(f"KOLIR-TESTS total={total} passed={passed} failed={failed} skipped={skipped} files={len(files)}")
    for module, (m_total, m_failed, m_skipped) in sorted(per_module.items()):
        print(f"KOLIR-TESTS-MODULE {module} total={m_total} failed={m_failed} skipped={m_skipped}")
    for line in failures:
        print(f"KOLIR-TEST-FAILED {line}")

    summary = os.environ.get("GITHUB_STEP_SUMMARY")
    if summary:
        with open(summary, "a", encoding="utf-8") as out:
            status = "✅" if failed == 0 and total > 0 else "❌"
            out.write(f"### {status} Юнит-тесты: {passed}/{total} прошли, упало {failed}, пропущено {skipped}\n\n")
            out.write("| Модуль | Тестов | Упало | Пропущено |\n|---|---|---|---|\n")
            for module, (m_total, m_failed, m_skipped) in sorted(per_module.items()):
                out.write(f"| {module} | {m_total} | {m_failed} | {m_skipped} |\n")
            if failures:
                out.write("\n**Упавшие тесты:**\n\n")
                for line in failures:
                    out.write(f"- `{line}`\n")

    if total == 0:
        print("KOLIR-TEST-FAILED тесты не найдены: JUnit XML пуст или отсутствует")
        return 1
    return 1 if failed else 0


if __name__ == "__main__":
    sys.exit(main(sys.argv[1] if len(sys.argv) > 1 else "."))
