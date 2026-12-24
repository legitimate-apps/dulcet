#!/usr/bin/env python3
from __future__ import annotations

from pathlib import Path
import fnmatch
import json
import re
import shlex
import sys


MAPPING_ENTRY = re.compile(
    r"^(?P<indent>\s*)(?P<key>[A-Za-z0-9_-]+|'[^']+'|\"[^\"]+\")\s*:(?P<value>.*)$",
)


def code_before_comment(line: str) -> str:
    """Remove a YAML comment without treating a quoted # as a comment."""
    quote: str | None = None
    escaped = False
    for index, character in enumerate(line):
        if quote == '"' and character == "\\" and not escaped:
            escaped = True
            continue
        if character in ("'", '"') and not escaped:
            if quote is None:
                quote = character
            elif quote == character:
                quote = None
        if character == "#" and quote is None and (index == 0 or line[index - 1].isspace()):
            return line[:index]
        escaped = False
    return line


def mapping_entry(line: str) -> tuple[int, str, str] | None:
    match = MAPPING_ENTRY.match(code_before_comment(line).rstrip())
    if not match:
        return None
    key = match.group("key")
    if key[:1] == key[-1:] and key.startswith(("'", '"')):
        key = key[1:-1]
    return len(match.group("indent")), key, match.group("value").strip()


# spec §21.6: the one job condition a gating leg may carry -- run when a plan job said so. The
# aggregator then checks the leg against the plan (plan-apple-legs require-leg) instead of requiring
# `success` outright: a planned leg must succeed and an unplanned one must be skipped. Any other
# job condition on a leg is one the aggregator cannot reason about.
PLAN_CONDITION = re.compile(r"^\$\{\{ (?:!cancelled\(\) && )?needs\.([\w-]+)\.outputs\.([\w-]+) == 'true' \}\}$")
LEG_CHECK = ["python3", "tools/ci/plan-apple-legs", "require-leg"]


def plan_condition(condition: str, needs: object) -> tuple[str, str] | None:
    """(plan job, output) when `condition` is exactly a plan condition on a job in `needs`."""
    text = condition.strip().strip("'\"")
    text = re.sub(r"\$\{\{\s*(.*?)\s*\}\}", lambda m: "${{ " + " ".join(m[1].split()) + " }}", text)
    if not text.startswith("${{"):
        text = "${{ " + " ".join(text.split()) + " }}"
    match = PLAN_CONDITION.match(text)
    if not match:
        return None
    if isinstance(needs, str):
        inner = needs.strip()
        inner = inner[1:-1] if inner.startswith("[") and inner.endswith("]") else inner
        needs = [item.strip().strip("'\"") for item in inner.split(",") if item.strip()]
    if not isinstance(needs, list) or match[1] not in needs:
        return None
    return match[1], match[2]


def block_end(lines: list[str], start: int, parent_indent: int) -> int:
    for index in range(start, len(lines)):
        code = code_before_comment(lines[index]).rstrip()
        if code and len(code) - len(code.lstrip()) <= parent_indent:
            return index
    return len(lines)


def workflow_triggers(lines: list[str]) -> set[str]:
    for index, line in enumerate(lines):
        entry = mapping_entry(line)
        if not entry or entry[0] != 0 or entry[1] != "on":
            continue
        _, _, value = entry
        if value:
            return set(re.findall(r"[A-Za-z_][A-Za-z0-9_-]*", value))

        end = block_end(lines, index + 1, 0)
        entries = [
            entry
            for nested_line in lines[index + 1:end]
            if (entry := mapping_entry(nested_line)) is not None
        ]
        if not entries:
            return set()
        trigger_indent = min(entry[0] for entry in entries)
        return {entry[1] for entry in entries if entry[0] == trigger_indent}
    return set()


def job_runner_values(lines: list[str]) -> list[tuple[str, str]]:
    """Return each direct job's name and complete runs-on YAML value."""
    for jobs_index, line in enumerate(lines):
        jobs_entry = mapping_entry(line)
        if jobs_entry and jobs_entry[0] == 0 and jobs_entry[1] == "jobs":
            break
    else:
        return []

    jobs_end = block_end(lines, jobs_index + 1, 0)
    entries = [
        (index, entry)
        for index in range(jobs_index + 1, jobs_end)
        if (entry := mapping_entry(lines[index])) is not None
    ]
    if not entries:
        return []
    job_indent = min(entry[0] for _, entry in entries)
    jobs = [(index, entry[1]) for index, entry in entries if entry[0] == job_indent]

    runner_values: list[tuple[str, str]] = []
    for job_position, (job_index, job_name) in enumerate(jobs):
        job_end = jobs[job_position + 1][0] if job_position + 1 < len(jobs) else jobs_end
        job_entries = [
            (index, entry)
            for index in range(job_index + 1, job_end)
            if (entry := mapping_entry(lines[index])) is not None
        ]
        if not job_entries:
            continue
        property_indent = min(entry[0] for _, entry in job_entries)
        for runs_on_index, (indent, key, value) in job_entries:
            if indent != property_indent or key != "runs-on":
                continue
            if value:
                runner_values.append((job_name, value))
            else:
                end = block_end(lines, runs_on_index + 1, indent)
                block_value = "\n".join(
                    code_before_comment(nested_line)
                    for nested_line in lines[runs_on_index + 1:end]
                )
                runner_values.append((job_name, block_value))
            break
    return runner_values


def contains_runner_label(value: str, label: str) -> bool:
    return re.search(
        rf"(?<![A-Za-z0-9_-]){re.escape(label)}(?![A-Za-z0-9_-])",
        value,
    ) is not None


def workflow_run_steps(text: str) -> list[dict[str, str]]:
    """Parse block-style jobs/steps mappings and their run scalars without dependencies.

    Only direct step properties count; env, names, comments and action inputs cannot
    supply a command. Flow mappings, aliases and folded scalars are not certified.
    A control using an unsupported representation must have a supported invocation.
    """
    lines = text.splitlines()
    steps: list[dict[str, str]] = []

    def default_shell(start: int, stop: int, indent: int) -> str | None:
        for i in range(start, stop):
            if mapping_entry(lines[i]) == (indent, "defaults", ""):
                end = min(block_end(lines, i + 1, indent), stop)
                for j in range(i + 1, end):
                    if mapping_entry(lines[j]) == (indent + 2, "run", ""):
                        run_end = min(block_end(lines, j + 1, indent + 2), end)
                        for raw in lines[j + 1:run_end]:
                            entry = mapping_entry(raw)
                            if entry and entry[:2] == (indent + 4, "shell"):
                                return entry[2].strip("\"'")
        return None

    inherited_shell = default_shell(0, len(lines), 0) or "bash"
    # Restrict discovery to jobs.<job>.steps, never a lookalike in env or run text.
    jobs_start = next((i for i, line in enumerate(lines)
                       if mapping_entry(line) == (0, "jobs", "")), None)
    if jobs_start is None:
        return steps
    jobs_end = block_end(lines, jobs_start + 1, 0)
    job_starts = [i for i in range(jobs_start + 1, jobs_end)
                  if (entry := mapping_entry(lines[i])) and entry[0] == 2]
    step_blocks: list[tuple[int, dict[str, str]]] = []
    for position, start in enumerate(job_starts):
        stop = job_starts[position + 1] if position + 1 < len(job_starts) else jobs_end
        metadata = {"inherited-shell": default_shell(start + 1, stop, 4) or inherited_shell}
        step_index = None
        for i in range(start + 1, stop):
            entry = mapping_entry(lines[i])
            if entry and entry[0] == 4:
                metadata[entry[1]] = entry[2]
                if entry[1:] == ("steps", ""):
                    step_index = i
        if step_index is not None:
            step_blocks.append((step_index, metadata))
    for index, job in step_blocks:
        indent = 4
        end = block_end(lines, index + 1, indent)
        starts = [i for i in range(index + 1, end)
                  if re.match(rf"^ {{{indent + 2}}}- ", lines[i])]
        for position, start in enumerate(starts):
            stop = starts[position + 1] if position + 1 < len(starts) else end
            properties: dict[str, str] = {}
            i = start
            while i < stop:
                raw = lines[i]
                if i == start:
                    raw = raw[:indent + 2] + "  " + raw[indent + 4:]
                prop = mapping_entry(raw)
                if prop and prop[0] == indent + 4:
                    _, key, value = prop
                    if value in {"|", "|-", "|+"}:
                        last = min(block_end(lines, i + 1, indent + 4), stop)
                        value = "\n".join(lines[i + 1:last])
                        i = last - 1
                    elif value.startswith('"'):
                        try:
                            value = json.loads(value)
                        except ValueError:
                            value = ""
                    elif value.startswith("'") and value.endswith("'"):
                        value = value[1:-1].replace("''", "'")
                    if key in properties:
                        # Duplicate properties are ambiguous, never a proof of wiring.
                        properties["continue-on-error"] = "ambiguous"
                    properties[key] = value
                i += 1
            properties.setdefault("shell", job["inherited-shell"])
            # A leg that runs when its plan says so still blocks: the required job fails unless a
            # planned leg succeeded (spec §21.6). Any other job condition can silence the control.
            conditional = "if" in job and plan_condition(job["if"], job.get("needs", "")) is None
            if job.get("continue-on-error", "false") != "false" or conditional:
                properties["continue-on-error"] = "job is not unconditionally blocking"
            steps.append(properties)
    return steps


def direct_commands(run: str) -> list[list[str]]:
    """The run script's direct shell commands, as words, that a failure would propagate from.

    Commands in compound statements, pipelines, command lists or substitutions are not
    direct. GitHub's default bash/sh run shell enables errexit, so a command after
    `set +e` is not direct either until errexit is restored.
    """
    commands: list[list[str]] = []
    depth = 0
    errexit = True
    for line in run.replace("\\\n", " ").splitlines():
        code = code_before_comment(line).strip()
        if not code:
            continue
        # Closing a block before considering the following direct command also
        # handles the multi-line if-false shape (not just a one-line spelling).
        if re.match(r"^(fi|done|esac)\b|^}", code):
            depth = max(0, depth - 1)
            continue
        if re.match(r"^(if|for|while|until|case|select)\b|^[\w]+\s*\(\)\s*{|^\{$", code):
            if not re.search(r";\s*(fi|done|esac)\s*$", code):
                depth += 1
            continue
        # A here-document contains data that can look exactly like commands.
        # Do not certify commands later in a block whose heredoc grammar we do
        # not interpret. Here-strings (<<<) are ordinary single-command input.
        if re.search(r"(?<!<)<<(?!<)", code):
            break
        if depth:
            continue
        if re.match(r"^set\s+\+\w*e", code):
            errexit = False
        if re.match(r"^set\s+-\w*e", code):
            errexit = True
        if re.match(r"^(exit|return|exec)\b", code):
            break
        # No shell operators, expansion-as-code or backgrounding in certified
        # commands. Quoted ordinary arguments and inline comments are supported.
        if not errexit or any(token in code for token in (";", "|", "&", "<", ">", "`", "$(")):
            continue
        try:
            words = shlex.split(code, comments=True)
        except ValueError:
            continue
        if words:
            commands.append(words)
    return commands


def blocking_controls(step: dict[str, str]) -> set[str]:
    """Recognize direct shell commands, not arbitrary shell programs as proofs.

    Commands in compound statements, pipelines, command lists or substitutions do
    not certify wiring. Runtime behavior inside the invoked tool remains its tests'
    responsibility. GitHub's default bash/sh run shell enables errexit.
    """
    if step.get("continue-on-error", "false") != "false" or "if" in step:
        return set()
    if step.get("shell", "bash") not in {"bash", "sh"}:
        return set()
    found: set[str] = set()
    for words in direct_commands(step.get("run", "")):
        command = words[1] if words[0] == "python3" and len(words) > 1 else words[0]
        if re.fullmatch(r"(?:\./)?tools/test-[\w.-]+", command):
            found.add(command.removeprefix("./"))
    return found


BLOCK_SCALARS = {"|", "|-", "|+", ">", ">-", ">+"}


def job_spans(lines: list[str]) -> list[tuple[str, int, int]]:
    """Each direct job under the top-level `jobs:` mapping, as (id, first line, end line)."""
    jobs_index = next((i for i, line in enumerate(lines) if mapping_entry(line) == (0, "jobs", "")),
                      None)
    if jobs_index is None:
        return []
    jobs_end = block_end(lines, jobs_index + 1, 0)
    entries = [(i, entry) for i in range(jobs_index + 1, jobs_end)
               if (entry := mapping_entry(lines[i])) is not None]
    if not entries:
        return []
    indent = min(entry[0] for _, entry in entries)
    starts = [(i, entry[1]) for i, entry in entries if entry[0] == indent]
    return [(name, start, starts[k + 1][0] if k + 1 < len(starts) else jobs_end)
            for k, (start, name) in enumerate(starts)]


def nested_mapping(lines: list[str], index: int, indent: int, stop: int) -> dict[str, str]:
    """The scalar entries of the block mapping that starts after lines[index], one level deeper."""
    end = min(block_end(lines, index + 1, indent), stop)
    entries = [(i, entry) for i in range(index + 1, end)
               if (entry := mapping_entry(lines[i])) is not None]
    if not entries:
        return {}
    child = min(entry[0] for _, entry in entries)
    result: dict[str, str] = {}
    for i, (entry_indent, key, value) in entries:
        if entry_indent != child:
            continue
        if value in BLOCK_SCALARS:
            last = min(block_end(lines, i + 1, entry_indent), end)
            value = "\n".join(line.strip() for line in lines[i + 1:last] if line.strip())
        result[key] = value
    return result


def job_properties(lines: list[str], start: int, end: int) -> dict[str, object]:
    """A job's direct properties: scalars as text, block mappings as dicts, block lists as lists."""
    entries = [(i, entry) for i in range(start + 1, end)
               if (entry := mapping_entry(lines[i])) is not None]
    properties: dict[str, object] = {}
    if not entries:
        return properties
    indent = min(entry[0] for _, entry in entries)
    for i, (entry_indent, key, value) in entries:
        if entry_indent != indent:
            continue
        if value:
            properties[key] = value
            continue
        block = lines[i + 1:min(block_end(lines, i + 1, entry_indent), end)]
        items = [code_before_comment(line).strip()[2:].strip() for line in block
                 if code_before_comment(line).strip().startswith("- ")]
        properties[key] = items if items and key != "steps" else nested_mapping(lines, i, entry_indent, end)
    return properties


def listed(value: object) -> list[str]:
    """`needs: a`, `needs: [a, b]` or a block list, as names."""
    if isinstance(value, list):
        return [item.strip("'\"") for item in value]
    if isinstance(value, str):
        text = value.strip()
        if text.startswith("[") and text.endswith("]"):
            text = text[1:-1]
        return [item.strip().strip("'\"") for item in text.split(",") if item.strip()]
    return []


def job_steps(lines: list[str], start: int, end: int) -> list[dict[str, object]]:
    """Each step of one job: direct properties as text, `with`/`env` as dicts of scalars."""
    steps_index = next((i for i in range(start + 1, end)
                        if (entry := mapping_entry(lines[i])) and entry[1:] == ("steps", "")), None)
    if steps_index is None:
        return []
    step_indent = mapping_entry(lines[steps_index])[0] + 2
    stop = min(block_end(lines, steps_index + 1, step_indent - 2), end)
    item = " " * step_indent + "- "
    starts = [i for i in range(steps_index + 1, stop) if lines[i].startswith(item)]
    steps: list[dict[str, object]] = []
    for position, first in enumerate(starts):
        last = starts[position + 1] if position + 1 < len(starts) else stop
        body = [" " * (step_indent + 2) + lines[first][len(item):]] + lines[first + 1:last]
        properties: dict[str, object] = {}
        index = 0
        while index < len(body):
            entry = mapping_entry(body[index])
            if entry and entry[0] == step_indent + 2:
                _, key, value = entry
                if value in BLOCK_SCALARS or not value:
                    block_stop = block_end(body, index + 1, step_indent + 2)
                    if value:
                        properties[key] = "\n".join(body[index + 1:block_stop])
                    else:
                        properties[key] = nested_mapping(body, index, step_indent + 2, len(body))
                    index = block_stop
                    continue
                properties[key] = value
            index += 1
        steps.append(properties)
    return steps


def expression(value: str) -> str:
    """Normalise the whitespace inside every ${{ }} so equal expressions compare equal."""
    return re.sub(r"\$\{\{\s*(.*?)\s*\}\}", lambda m: "${{ " + " ".join(m[1].split()) + " }}",
                  value.strip().strip("'\""))


def evidence_commands(source: str) -> list[list[str]]:
    """Expand local shell functions with positional/scalar arguments for inventory.

    This is deliberately bounded, not a shell interpreter: workflow environment,
    command substitutions and computed selectors remain unresolved. Definitions do
    not supply evidence until a call is present in this source. No bindings cross
    a source boundary. Runtime branch selection remains verify-parity-evidence's job.
    """
    lines = [code_before_comment(line).strip() for line in source.splitlines()]
    lines = "\n".join(lines).replace("\\\n", " ").splitlines()
    functions: dict[str, list[str]] = {}
    top: list[str] = []
    index = 0
    while index < len(lines):
        match = re.fullmatch(r"([A-Za-z_]\w*)\(\)\s*\{", lines[index])
        if match:
            body: list[str] = []
            index += 1
            while index < len(lines) and lines[index] != "}":
                body.append(lines[index])
                index += 1
            functions[match[1]] = body
        else:
            top.append(lines[index])
        index += 1

    def expand(body: list[str], values: dict[str, str], stack: tuple[str, ...]) -> list[list[str]]:
        commands: list[list[str]] = []
        for line in body:
            try:
                words = shlex.split(line, comments=True)
            except ValueError:
                continue
            words = [re.sub(r"\$(?:\{(\w+)\}|(\w+))",
                            lambda m: values.get(m[1] or m[2], m[0]), word)
                     for word in words]
            if not words:
                continue
            if len(words) == 1 and re.match(r"^[A-Za-z_]\w*=", words[0]):
                key, value = words[0].split("=", 1)
                values[key] = value
                continue
            if words[0] in functions:
                name = words[0]
                if name not in stack:
                    arguments = {str(i): value for i, value in enumerate(words[1:], 1)}
                    commands.extend(expand(functions[name], {**values, **arguments}, (*stack, name)))
                continue
            commands.append(words)
        return commands

    return expand(top, {}, ())


def method_emission_associations(source: str, cited: dict[str, set[str]]) -> set[tuple[str, str]]:
    """Account for cited identities via method, whole-target or package test runs."""
    resolved: set[tuple[str, str]] = set()
    selected: set[tuple[str, str]] = set()
    package = None
    for words in evidence_commands(source):
        if words[0] == "cd" and len(words) == 2:
            package = Path(words[1]) / "Package.swift"
        # Environment assignments may precede the executable.
        command = next((i for i, word in enumerate(words) if not re.match(r"^\w+=", word)), 0)
        if words[command] == "xcodebuild":
            selected = set()
            selectors = [word.split(":", 1)[1] for word in words if word.startswith("-only-testing:")]
            for selector in selectors:
                parts = selector.split("/")
                if any(not re.fullmatch(r"[A-Za-z_]\w*", part) for part in parts):
                    continue
                if len(parts) == 3:
                    selected.update((name, parts[2]) for name in cited.get(parts[2], set()))
                elif len(parts) == 1:
                    selected.update((parts[0], method) for method, names in cited.items()
                                    if parts[0] in names)
            # An unfiltered package scheme runs its declared test targets. Read the
            # actual manifest; merely emitting a target's name is never sufficient.
            if not selectors and package and package.is_file() and "-scheme" in words:
                scheme = words[words.index("-scheme") + 1]
                if scheme == package.parent.name + "-Package":
                    targets = re.findall(r'\.testTarget\(\s*name:\s*"(\w+)"', package.read_text())
                    selected.update((target, method) for target in targets
                                    for method, names in cited.items() if target in names)
            # Filtering an otherwise whole-suite invocation needs explicit support.
            if any(word.startswith("-skip-testing:") for word in words):
                selected = set()
        native_command = command + 1 if words[command] == "run:" and command + 1 < len(words) else command
        proof = "tools/ci/run-discover-wishlist-proofs"
        position = native_command if words[native_command] == proof else None
        if words[native_command] == "tools/ci/with-discover-wishlist-fixture" and "--" in words:
            after = words.index("--") + 1
            if after < len(words) and words[after] == proof:position = after
        if position is not None:
            arguments = words[position + 1:]
            mode = next((word for word in arguments if word in {"iphone", "ipad", "macos"}), "")
            # Each invocation emits an exact legacy or shelf inventory. The native runtime
            # guard independently requires those identities and the matching device idiom.
            sys.path.insert(0, str(Path(__file__).resolve().parent / "ci"))
            from discover_proof_report import expected_suite, expected_tests, shelf_tests
            inventory = (shelf_tests(mode) if "--shelves" in arguments else expected_tests(mode)) if mode and "--build-for-testing" not in arguments else []
            selected = {(expected_suite(mode), method) for method in inventory
                        if expected_suite(mode) in cited.get(method, set())}
        if words[:2] == ["python3", "tools/swift-testing-junit"]:
            if len(words) == 5:
                resolved.update(pair for pair in selected if pair[0] == words[4])
            selected = set()
    return resolved



# --- Artifact names across partial re-runs -------------------------------------------------------
# "Re-run failed jobs" (and "Re-run this job") re-runs only the chosen jobs and their dependents, as a
# new attempt; the jobs it leaves alone keep what their earlier attempt uploaded. So a job that
# downloads another job's artifact must name the attempt that PRODUCED it, carried as an output of
# the producing job -- never its own `github.run_attempt`. The pairing below is checked by evaluating
# each upload name the way Actions would, for the matrix member the attempt output reports, because
# a name that is merely similar can pair one surface's evidence with another surface's attempt.

class Opaque:
    """A value only the runner knows. It may appear in a name, and nothing may compute with it."""

    def __init__(self, text: str) -> None:
        self.text = text


class Unresolved(Exception):
    pass


EXPRESSION_TOKEN = re.compile(
    r"\s*(?:(?P<string>'(?:[^']|'')*')|(?P<number>-?\d+(?:\.\d+)?)|(?P<op>&&|\|\||==|!=|[!(),])"
    r"|(?P<ident>[A-Za-z_][\w-]*(?:\.[A-Za-z_][\w-]*)*))",
)


def evaluate_expression(source: str, bindings: dict[str, object]) -> object:
    """Evaluate the small subset of Actions expressions that artifact names use.

    Literals, context paths, ==, !=, !, &&, || and format(). An unbound context path is Opaque and
    may only stand alone; any operator applied to it raises Unresolved, so an expression this cannot
    decide never passes as decided.
    """
    tokens: list[tuple[str, str]] = []
    position = 0
    while position < len(source):
        if not source[position:].strip():
            break
        match = EXPRESSION_TOKEN.match(source, position)
        if not match:
            raise Unresolved(source)
        kind = match.lastgroup or ""
        tokens.append((kind, match.group(kind)))
        position = match.end()
    index = 0

    def peek() -> tuple[str, str] | None:
        return tokens[index] if index < len(tokens) else None

    def take(value: str | None = None) -> tuple[str, str]:
        nonlocal index
        token = peek()
        if token is None or (value is not None and token[1] != value):
            raise Unresolved(source)
        index += 1
        return token

    def known(value: object) -> object:
        if isinstance(value, Opaque):
            raise Unresolved(value.text)
        return value

    def truthy(value: object) -> bool:
        return known(value) not in (False, 0, "", None)

    def number(value: object) -> float:
        if value is None:
            return 0.0
        if isinstance(value, bool):
            return 1.0 if value else 0.0
        if isinstance(value, (int, float)):
            return float(value)
        try:
            return float(str(value).strip() or 0)
        except ValueError:
            return float("nan")

    def equal(left: object, right: object) -> bool:
        left, right = known(left), known(right)
        if isinstance(left, str) and isinstance(right, str):
            return left.lower() == right.lower()
        return number(left) == number(right)

    def text(value: object) -> str:
        value = known(value)
        if value is None:
            return ""
        if isinstance(value, bool):
            return "true" if value else "false"
        if isinstance(value, float) and value.is_integer():
            return str(int(value))
        return str(value)

    def primary() -> object:
        kind, value = take()
        if kind == "string":
            return value[1:-1].replace("''", "'")
        if kind == "number":
            return float(value)
        if value == "(":
            result = either()
            take(")")
            return result
        if kind != "ident":
            raise Unresolved(source)
        if value in ("true", "false"):
            return value == "true"
        if value == "null":
            return None
        if peek() == ("op", "("):
            take("(")
            arguments = [either()]
            while peek() == ("op", ","):
                take(",")
                arguments.append(either())
            take(")")
            if value != "format":
                raise Unresolved(value)
            template = text(arguments[0])
            return re.sub(r"\{(\d+)\}", lambda m: text(arguments[1 + int(m[1])]), template)
        return bindings.get(value, Opaque(value))

    def unary() -> object:
        if peek() == ("op", "!"):
            take("!")
            return not truthy(unary())
        return primary()

    def comparison() -> object:
        left = unary()
        while peek() in (("op", "=="), ("op", "!=")):
            operator = take()[1]
            same = equal(left, unary())
            left = same if operator == "==" else not same
        return left

    def conjunction() -> object:
        left = comparison()
        while peek() == ("op", "&&"):
            take("&&")
            right = comparison()
            left = right if truthy(left) else left
        return left

    def either() -> object:
        left = conjunction()
        while peek() == ("op", "||"):
            take("||")
            right = conjunction()
            left = left if truthy(left) else right
        return left

    result = either()
    if index != len(tokens):
        raise Unresolved(source)
    return result


def evaluate_template(value: str, bindings: dict[str, object]) -> str:
    """Substitute every ${{ }} in a workflow string. An Opaque result is written back unevaluated."""
    def one(match: re.Match[str]) -> str:
        result = evaluate_expression(match[1], bindings)
        if isinstance(result, Opaque):
            return "${{ " + result.text + " }}"
        if result is None:
            return ""
        if isinstance(result, bool):
            return "true" if result else "false"
        if isinstance(result, float) and result.is_integer():
            return str(int(result))
        return str(result)

    return re.sub(r"\$\{\{\s*(.*?)\s*\}\}", one, value)


ATTEMPT_CONTEXT = "github.run_attempt"
# The download-artifact inputs that choose WHICH artifact is read. `path` only says where it lands.
SELECTING_INPUTS = ("name", "pattern", "artifact-ids")
# Inputs that point download-artifact at another run or repository.
CROSS_RUN_INPUTS = {"run-id", "github-token", "repository"}
ATTEMPT_OUTPUT = re.compile(r"^\$\{\{ (?:(?P<guard>.+?) && )?github\.run_attempt(?: \|\| '')? \}\}$")
MATRIX_TERM = re.compile(
    r"^matrix\.(?P<key>[\w-]+) == (?P<value>'(?:[^']|'')*'|-?\d+(?:\.\d+)?|true|false)$",
)


def attempt_output_bindings(value: str, matrix: bool) -> dict[str, object] | str:
    """The matrix bindings under which an attempt output reports, or why it cannot be one.

    A plain job reports `${{ github.run_attempt }}`. A matrix job combines every member's outputs
    into one set, so it needs one output per member it reports for, each guarded to that member:
    `${{ matrix.surface == 'tv' && github.run_attempt || '' }}`.
    """
    match = ATTEMPT_OUTPUT.match(expression(value))
    if not match:
        return "is not an attempt output (${{ github.run_attempt }}, guarded per matrix member)"
    guard = match["guard"]
    if not matrix:
        return {} if guard is None and "||" not in expression(value) else (
            "guards an attempt output in a job without a matrix")
    if guard is None:
        return ("reports ${{ github.run_attempt }} from EVERY matrix member, so it holds whichever "
                "member finished last; guard it to one member")
    bindings: dict[str, object] = {}
    for term in guard.split(" && "):
        term_match = MATRIX_TERM.match(term.strip())
        if not term_match:
            return f"guards on {term.strip()!r}; only matrix.<key> == <literal> terms are understood"
        bindings["matrix." + term_match["key"]] = evaluate_expression(term_match["value"], {})
    return bindings


def partial_rerun_errors(workflow: Path, lines: list[str]) -> list[str]:
    found: list[str] = []
    spans = {name: (start, end) for name, start, end in job_spans(lines)}
    properties = {name: job_properties(lines, start, end) for name, (start, end) in spans.items()}
    steps = {name: job_steps(lines, start, end) for name, (start, end) in spans.items()}

    def uses(step: dict[str, object], action: str) -> bool:
        return str(step.get("uses", "")).startswith(f"actions/{action}@")

    for job, job_steps_list in steps.items():
        for step in job_steps_list:
            if not uses(step, "upload-artifact"):
                continue
            name = expression(str((step.get("with") or {}).get("name", "")))
            if ATTEMPT_CONTEXT not in name:
                found.append(
                    f"{workflow}: job {job} uploads {name or 'an unnamed artifact'} without "
                    "${{ github.run_attempt }} in its name; a re-run of the job can collide with "
                    "the earlier attempt's artifact (upload-artifact@v4 documents a failure when the "
                    "name already exists), and overwrite: true would delete that attempt's "
                    "evidence",
                )

    for job, job_steps_list in steps.items():
        needed = listed(properties[job].get("needs"))
        for step in job_steps_list:
            if not uses(step, "download-artifact"):
                continue
            inputs = {key: expression(str(value))
                      for key, value in (step.get("with") or {}).items()}
            label = step.get("name") or step.get("uses")
            foreign = sorted(set(inputs) & CROSS_RUN_INPUTS)
            if foreign:
                found.append(
                    f"{workflow}: job {job} step {label!r} sets {', '.join(foreign)}, so it can read "
                    "another run's artifacts; evidence for this run's check must come from this run",
                )
                continue
            if any(ATTEMPT_CONTEXT in inputs.get(key, "") for key in SELECTING_INPUTS):
                found.append(
                    f"{workflow}: job {job} step {label!r} downloads by its OWN attempt; "
                    "\"Re-run failed jobs\" does not re-run the job that passed, so that name was "
                    "never uploaded -- name the producing job's attempt output instead",
                )
                continue
            name = inputs.get("name", "")
            references = re.findall(r"needs\.([\w-]+)\.outputs\.([\w-]+)", name)
            if not name or not references:
                found.append(
                    f"{workflow}: job {job} step {label!r} must download by an exact name that "
                    "carries the producing job's attempt output (needs.<job>.outputs.<attempt>); "
                    "every upload is attempt-scoped",
                )
                continue
            for producer, output in references:
                if producer not in spans or producer not in needed:
                    found.append(
                        f"{workflow}: job {job} step {label!r} reads needs.{producer}, which it "
                        "does not need; the output is empty and the name matches nothing",
                    )
                    continue
                outputs = properties[producer].get("outputs")
                value = outputs.get(output, "") if isinstance(outputs, dict) else ""
                # job_properties reads a strategy whose matrix has an `include:` list as a list,
                # so look for the `matrix:` key under `strategy:` directly.
                producer_start, producer_end = spans[producer]
                matrix = "strategy" in properties[producer] and any(
                    (entry := mapping_entry(line)) is not None and entry[1] == "matrix"
                    for line in lines[producer_start + 1:producer_end])
                bindings = attempt_output_bindings(value, matrix) if value else (
                    "is not defined")
                if isinstance(bindings, str):
                    found.append(
                        f"{workflow}: job {producer} output {output} {bindings}, so {job} cannot "
                        "name the artifact that job's latest execution uploaded",
                    )
                    continue
                bindings = {
                    **bindings,
                    "github.job": producer,
                    ATTEMPT_CONTEXT: Opaque(f"needs.{producer}.outputs.{output}"),
                }
                produced = set()
                for upload in steps[producer]:
                    if not uses(upload, "upload-artifact"):
                        continue
                    try:
                        produced.add(evaluate_template(
                            expression(str((upload.get("with") or {}).get("name", ""))), bindings))
                    except Unresolved:
                        continue
                if name not in produced:
                    found.append(
                        f"{workflow}: job {job} step {label!r} downloads {name}, which no upload "
                        f"in {producer} produces for the member its {output} output reports",
                    )
    return found


# The checks branch protection requires, matched on a job's id or its name. One that needs other
# jobs or downloads artifacts gates a merge on their outcome, so it is held to the aggregator rules
# below whether or not it currently verifies anything.
REQUIRED_CHECKS = {"apple-ci", "core-ci", "parity-gate"}
# Shell reads of Actions artifacts: `gh run download`, or the artifacts REST API by its path. Local
# paths that merely contain "artifacts" (`ls build/artifacts/1`) are not reads and do not match.
ARTIFACT_READ_IN_SHELL = re.compile(
    r"\bgh\s+run\s+download\b|\brepos/\S+/actions/(?:runs/\S+/)?artifacts\b")
# A verify call anywhere in a run block, direct or not: a call wrapped in `|| true` must not stop
# the job counting as an aggregator, or defanging the call would also exempt it from the rules.
VERIFY_MENTION = re.compile(r"\bpython3\s+tools/verify-parity-evidence\b")


def aggregator_errors(workflow: Path, lines: list[str]) -> list[str]:
    """The gate every evidence-reading job must be: results first, then evidence, no escape hatch.

    An aggregator is a job that runs `tools/verify-parity-evidence`, or a required check
    (REQUIRED_CHECKS, by job id or name) that needs other jobs or downloads artifacts. A job that
    only downloads -- a summary, or one half of a split release -- is not an aggregator: it is held
    to the naming and attempt rules in partial_rerun_errors(), and to nothing here but the shell-read
    ban, because nothing it does certifies evidence. An aggregator's
    evidence-reading is sound only if the jobs it reads from SUCCEEDED in the execution whose
    artifact it downloads, so for every job it needs it must test `needs.<job>.result` equal to
    `success`, in an unconditional, blocking step, BEFORE its first download: evidence from an
    execution that did not succeed is then never read at all. It must run `if: always()` (a failed
    job would otherwise skip it, and a skipped required check does not block a merge), make exactly
    one direct, unconditional verify call after every download, download unconditionally into the
    paths that call reads, and read every attempt output its producers export for it. No job it
    needs, and not the aggregator itself, may set job-level `continue-on-error`.

    spec §21.6 admits one job condition on a leg: `if: ${{ needs.<plan>.outputs.<key> == 'true' }}`,
    where <plan> is an unconditional leg it needs. Such a leg is checked, before any download, with
    `python3 tools/ci/plan-apple-legs require-leg "$PLANNED" "$RESULT"` (planned and succeeded, or
    unplanned and skipped), and every download and the verify call must then carry exactly the
    conjunction of every such condition, so evidence is read only on a run that planned every leg.

    What this cannot see, because it reads the workflow text and does not execute it: artifact
    reads inside a script a step invokes, through a composite or local action, via `curl` with a
    computed URL, or via actions/upload-artifact/merge. Shell reads it can recognise -- `gh run
    download`, or an artifacts REST path -- are rejected in ANY job of any workflow, because the
    rules above cannot reason about them; use actions/download-artifact by exact name instead.
    """
    found: list[str] = []
    spans = {name: (start, end) for name, start, end in job_spans(lines)}
    properties = {name: job_properties(lines, start, end) for name, (start, end) in spans.items()}
    steps = {name: job_steps(lines, start, end) for name, (start, end) in spans.items()}

    def downloads(step: dict[str, object]) -> bool:
        return str(step.get("uses", "")).startswith("actions/download-artifact@")

    for job, job_steps_list in steps.items():
        for step in job_steps_list:
            if ARTIFACT_READ_IN_SHELL.search(code_before_comment(str(step.get("run", "")))):
                found.append(
                    f"{workflow}: job {job} step {step.get('name') or 'run'!r} reads artifacts "
                    "from the shell (gh run download or the artifacts API), which the aggregator "
                    "rules cannot check; use actions/download-artifact by exact name",
                )

    def required_check(job: str) -> bool:
        return (job in REQUIRED_CHECKS
                or str(properties[job].get("name", "")).strip("'\"") in REQUIRED_CHECKS)

    def verifies(job: str) -> bool:
        return any(VERIFY_MENTION.search(code_before_comment(line))
                   for step in steps[job] for line in str(step.get("run", "")).splitlines())

    aggregators = sorted(
        job for job in spans
        if verifies(job)
        or (required_check(job) and (listed(properties[job].get("needs"))
                                     or any(downloads(step) for step in steps[job]))))
    for aggregator in aggregators:
        props = properties[aggregator]
        agg_steps = steps[aggregator]
        needed = listed(props.get("needs"))
        required = required_check(aggregator)
        legs = sorted(set(spans) - {aggregator}) if required else sorted(needed)
        if required:
            if aggregator in REQUIRED_CHECKS and str(props.get("name", "")).strip("'\"") != aggregator:
                found.append(
                    f"{workflow}: job {aggregator} must be named exactly {aggregator}; branch "
                    "protection matches the check by name",
                )
            if sorted(needed) != legs:
                found.append(
                    f"{workflow}: job {aggregator} must need every leg {legs}, "
                    f"and needs {sorted(needed)}",
                )
        # Without always(), a failed leg SKIPS the aggregator, and a skipped required check does not
        # block a merge. `!cancelled()` fails the same way for a cancelled run, and success() is the
        # default this replaces.
        if expression(str(props.get("if", ""))) not in ("${{ always() }}", "always()"):
            found.append(
                f"{workflow}: job {aggregator} must run if: ${{{{ always() }}}}; otherwise a "
                "failed leg skips it, and a skipped required check does not block a merge",
            )
        environment = props.get("env") if isinstance(props.get("env"), dict) else {}
        # Where each `test "$X" = success` is: only unconditional, blocking shell steps count.
        tested_at: dict[str, int] = {}
        leg_checked_at: dict[tuple[str, str], int] = {}
        for index, step in enumerate(agg_steps):
            if "if" in step or step.get("continue-on-error", "false") != "false":
                continue
            if str(step.get("shell", "bash")) not in {"bash", "sh"}:
                continue
            for words in direct_commands(str(step.get("run", ""))):
                if (len(words) == 4 and words[0] == "test" and words[2] in {"=", "=="}
                        and words[3] == "success"):
                    tested_at.setdefault(words[1].strip("${}"), index)
                if len(words) == 5 and words[:3] == LEG_CHECK:
                    leg_checked_at.setdefault((words[3].strip("${}"), words[4].strip("${}")), index)
        download_steps = [index for index, step in enumerate(agg_steps) if downloads(step)]
        first_download = min(download_steps, default=len(agg_steps))
        # spec §21.6: legs that run only when a plan job says so. Every evidence step must then be
        # gated on ALL of their conditions, so evidence is read only on a run that planned every leg,
        # and each such leg is checked against its plan instead of against `success` alone.
        full_plan: set[str] = set()
        for leg in legs:
            bound = {name for name, value in environment.items()
                     if expression(value) == f"${{{{ needs.{leg}.result }}}}"}
            if "if" in properties[leg]:
                planned = plan_condition(str(properties[leg]["if"]), properties[leg].get("needs"))
                if planned is None or planned[0] not in legs or "if" in properties[planned[0]]:
                    found.append(
                        f"{workflow}: job {leg} carries a condition {aggregator} cannot check; a "
                        "gating leg may only run if: ${{ needs.<plan>.outputs.<key> == 'true' }}, "
                        "where <plan> is an unconditional job it needs",
                    )
                    continue
                full_plan.add(f"needs.{planned[0]}.outputs.{planned[1]} == 'true'")
                plans = {name for name, value in environment.items()
                         if expression(value) == f"${{{{ needs.{planned[0]}.outputs.{planned[1]} }}}}"}
                checked = [index for (plan_name, result_name), index in leg_checked_at.items()
                           if plan_name in plans and result_name in bound]
                if not checked:
                    found.append(
                        f"{workflow}: job {aggregator} must check needs.{leg}.result against "
                        f"needs.{planned[0]}.outputs.{planned[1]} with "
                        f"{' '.join(LEG_CHECK)} in an unconditional step; a planned leg must "
                        "succeed and an unplanned one must be skipped",
                    )
                elif min(checked) > first_download:
                    found.append(
                        f"{workflow}: job {aggregator} checks needs.{leg}.result only after "
                        "downloading evidence; check every result first",
                    )
                continue
            positions = [tested_at[name] for name in bound if name in tested_at]
            if not positions:
                found.append(
                    f"{workflow}: job {aggregator} must require needs.{leg}.result to "
                    "equal success in an unconditional step; any other test lets a cancelled or "
                    "skipped leg pass",
                )
            elif min(positions) > first_download:
                found.append(
                    f"{workflow}: job {aggregator} tests needs.{leg}.result only after downloading "
                    "evidence; test every result first, so evidence from an execution that did not "
                    "succeed is never read",
                )

        # The evidence check is the other half of what the aggregator is for, and it is as easy to
        # defang as the result test: `continue-on-error`, a step `if:`, `|| true`, or a position
        # before the downloads each leave the aggregator green with the evidence unchecked. So
        # exactly one step makes the verify call as a direct command, unconditionally, after every
        # download -- and no download may be made optional either, or the call would read an empty
        # directory.
        verify_steps = [index for index, step in enumerate(agg_steps)
                        if any(words[:2] == ["python3", "tools/verify-parity-evidence"]
                               for words in direct_commands(str(step.get("run", ""))))]
        # parity-gate cites no JUnit: it reads no artifact, only the result of its one checks job.
        if len(verify_steps) != 1 and not (aggregator == "parity-gate" and not verify_steps and not download_steps):
            found.append(
                f"{workflow}: job {aggregator} must make exactly one direct "
                f"python3 tools/verify-parity-evidence call, and makes {len(verify_steps)}; a call "
                "inside a condition, a list or a pipeline cannot fail the job",
            )
        for index in verify_steps + download_steps:
            step = agg_steps[index]
            gate = expression(str(step.get("if", "")))
            gate = gate[4:-3] if gate.startswith("${{ ") and gate.endswith(" }}") else gate
            gated = bool(full_plan) and {term.strip() for term in gate.split("&&")} == full_plan
            if (("if" in step and not gated)
                    or step.get("continue-on-error", "false") != "false"):
                found.append(
                    f"{workflow}: job {aggregator} step "
                    f"{step.get('name') or step.get('uses')!r} must be unconditional and blocking "
                    f"(no if:, no continue-on-error); otherwise {aggregator} passes with the "
                    "evidence unchecked" + (
                        f" -- the one condition allowed is every plan together: "
                        f"{' && '.join(sorted(full_plan))}" if full_plan else ""),
                )
            elif full_plan and not gated:
                found.append(
                    f"{workflow}: job {aggregator} step "
                    f"{step.get('name') or step.get('uses')!r} must run only when every leg was "
                    f"planned ({' && '.join(sorted(full_plan))}); a skipped leg uploaded nothing",
                )
        if verify_steps and download_steps and max(download_steps) > min(verify_steps):
            found.append(
                f"{workflow}: job {aggregator} verifies evidence before every download "
                "has run; the verify call would read directories that are not there yet",
            )
        download_paths = {expression(str((agg_steps[index].get("with") or {}).get("path", "")))
                          for index in download_steps}
        download_names = " ".join(expression(str((agg_steps[index].get("with") or {})
                                                 .get("name", "")))
                                  for index in download_steps)
        for argument in [argument
                         for step in agg_steps
                         for words in evidence_commands(str(step.get("run", "")))
                         if words[:2] == ["python3", "tools/verify-parity-evidence"]
                         for argument in words[2:]]:
            if not argument.startswith("$RUNNER_TEMP/") and argument not in download_paths:
                found.append(
                    f"{workflow}: verify-parity-evidence reads {argument}, which "
                    f"{aggregator} never downloads; it would be empty on that machine",
                )
        # A producer exports an attempt output only so that this job can name its evidence. One the
        # aggregator never reads is a surface whose evidence nobody checks.
        for leg in legs:
            outputs = properties[leg].get("outputs")
            for output, value in (outputs.items() if isinstance(outputs, dict) else []):
                if (ATTEMPT_CONTEXT in value
                        and f"${{{{ needs.{leg}.outputs.{output} }}}}" not in download_names):
                    found.append(
                        f"{workflow}: job {leg} exports attempt output {output}, which no "
                        f"{aggregator} download names; that evidence is never read",
                    )
        for job_name in [aggregator, *legs]:
            if job_name in properties and properties[job_name].get(
                    "continue-on-error", "false") != "false":
                found.append(
                    f"{workflow}: job {job_name} sets continue-on-error; a required "
                    "job that cannot fail the run is not a gate",
                )
    return found


errors: list[str] = []
workflows = sorted(Path(".github/workflows").glob("*.yml"))
if not workflows:
    errors.append("no workflows found")

# The one exemption from cancel-in-progress: true. Cancelling release.yml mid-upload can leave a
# build App Store Connect has already received under a number the next run would reuse, which
# Apple rejects as a duplicate -- so a newer dispatch must queue behind a running release, never
# replace it. Narrow on purpose: only a file named release.yml, only while it is
# workflow_dispatch-only (nothing automatic can pile up behind it), and only with an explicit
# `cancel-in-progress: false`.
def release_cancellation_exempt(workflow: Path, text: str) -> bool:
    return (
        workflow.name == "release.yml"
        and workflow_triggers(text.splitlines()) == {"workflow_dispatch"}
        and re.search(r"(?m)^  cancel-in-progress: false\s*$", text) is not None
    )


def cancels_in_progress(lines: list[str]) -> bool:
    """A TOP-LEVEL `concurrency:` mapping whose own `cancel-in-progress` is true.

    A substring test accepted the phrase anywhere -- in a comment, or on one job's concurrency
    while the others queue behind superseded runs holding a capped macOS slot.
    """
    for index, line in enumerate(lines):
        if mapping_entry(line) == (0, "concurrency", ""):
            return nested_mapping(lines, index, 0, len(lines)).get("cancel-in-progress") == "true"
    return False


def discover_native_condition_errors(lines: list[str]) -> list[str]:
    """Planned native proofs collect evidence even if a preceding baseline leg fails.

    The aggregate still requires every leg to succeed. Cancellation stops all remaining work.
    """
    result = []
    expected = "${{ !cancelled() && needs.apple-plan.outputs.discover == 'true' }}"
    for name, start, end in job_spans(lines):
        if name in {"discover-wishlist-iphone", "discover-wishlist-ipad", "discover-wishlist-macos"}:
            if job_properties(lines, start, end).get("if") != expected:
                result.append(f"job {name} must run every planned native proof unless cancelled")
    return result


def discover_diagnostic_selector_errors(lines: list[str]) -> list[str]:
    """A focused reproduction cannot narrow a default, push or plain dispatch run."""
    expected = "${{ inputs.discover_only == true && inputs.discover_ipad_case == 'sidebar' && 'DulcetDiscoverWishlistIPadUITests/testIPadSidebarSelectionSurvivesWishlistDetailAndResize' || inputs.discover_only == true && inputs.discover_ipad_case == 'everywhere' && 'DulcetDiscoverWishlistIPadUITests/testEverywhereQueryPagesAndHeldRouting' || inputs.discover_only == true && inputs.discover_ipad_case == 'offline' && 'DulcetDiscoverWishlistIPadUITests/testOfflineWishRelaunchRemoveAndScanArrival' || 'DulcetDiscoverWishlistIPadUITests' }}"
    errors = []
    for line in lines:
        entry = mapping_entry(line)
        if entry and entry[1] == "DULCET_DISCOVER_ONLY_TEST" and entry[2] != expected:
            errors.append("Discover native selector must guard every focused case with discover_only == true and fall back to the complete iPad suite")
    return errors


def discover_ios_test_compile_errors(lines: list[str]) -> list[str]:
    """Discover integration compiles shared test sources for iOS, not only its framework."""
    spans=list(job_spans(lines))
    if not any(name in {'discover-wishlist-iphone','discover-wishlist-ipad'} for name,_,_ in spans):
        return []
    for name,start,end in spans:
        if name!='apple-conformance-core':continue
        for step in job_steps(lines,start,end):
            if step.get('if') or step.get('continue-on-error','false')!='false':continue
            for words in evidence_commands(str(step.get('run',''))):
                command=next((i for i,word in enumerate(words) if not re.match(r'^\w+=',word)),0)
                if (words[command] in {'./gradlew','tools/run-gradle-exclusive'}
                    and ':core:compileTestKotlinIosSimulatorArm64' in words
                    and not set(words).intersection({'-x','--exclude-task','-m','--dry-run'})):
                    return []
        return ['Discover integration must compile :core:compileTestKotlinIosSimulatorArm64 in a blocking apple-conformance-core step']
    return []


def discover_native_fixture_errors(lines: list[str]) -> list[str]:
    """Each dedicated native job drives its full mode inside the finite fixture."""
    errors = []
    for name, start, end in job_spans(lines):
        modes = {"discover-wishlist-" + mode: mode for mode in ("iphone", "ipad", "macos", "android")}
        if name not in modes:
            continue
        invoked = False
        for step in job_steps(lines, start, end):
            if step.get("if") or step.get("continue-on-error", "false") != "false":
                continue
            inputs = step.get("with") or {}
            source = str(step.get("run", "")) + "\n" + str(inputs.get("script", ""))
            for words in evidence_commands(source):
                command = next((i for i, word in enumerate(words) if not re.match(r"^\w+=", word)), 0)
                if words[command] != "tools/ci/with-discover-wishlist-fixture" or "--" not in words:
                    continue
                child = words[words.index("--") + 1:]
                if child == ["tools/ci/run-discover-wishlist-proofs", modes[name]]:
                    invoked = True
        if not invoked:
            errors.append(f"job {name} must execute its full native mode inside with-discover-wishlist-fixture in a blocking step")
    return errors


def discover_parity_artifact_path_errors(lines: list[str]) -> list[str]:
    """Restore the directory stripped from each single-directory Discover JUnit upload."""
    spans = {name: (start, end) for name, start, end in job_spans(lines)}
    if 'apple-ci' not in spans:
        return []
    consumers = job_steps(lines, *spans['apple-ci'])
    errors = []
    for mode in ('macos', 'iphone', 'ipad'):
        job = 'discover-wishlist-' + mode
        if job not in spans:
            continue
        artifact = 'dulcet-apple-parity-evidence-' + job + '-'
        directory = '${{ runner.temp }}/dulcet-discover-' + mode + '-junit'
        for role, steps, action in (
            ('upload', job_steps(lines, *spans[job]), 'actions/upload-artifact@'),
            ('download', consumers, 'actions/download-artifact@'),
        ):
            paths = [str(step.get('with', {}).get('path', '')).strip("\"'")
                     for step in steps
                     if str(step.get('uses', '')).startswith(action)
                     and str(step.get('with', {}).get('name', '')).startswith(artifact)]
            if paths != [directory]:
                errors.append(f'Discover {mode} parity artifact must {role} exactly {directory}; single-directory uploads contain bare JUnit files')
    return errors


# spec §21.1 caveat 1: runs-on for every job is a STANDARD hosted label and nothing else. A larger
# runner is billed even on a public repository and fails as a bill, not as a red build, so this is
# an allowlist rather than a list of forbidden suffixes: any label not matched here is refused,
# including larger-runner spellings nobody thought to forbid. Self-hosted labels are judged by the
# workflow_dispatch-only rule below instead (spec §21.3.1).
# xcode-27 is the standard Apple preview image; keep it in the Apple slot and evidence checks.
STANDARD_RUNNER = re.compile(r"ubuntu-latest|ubuntu-[0-9]+\.04|xcode-27")

for workflow in workflows:
    text = workflow.read_text()
    lines = text.splitlines()
    if not cancels_in_progress(lines) and not release_cancellation_exempt(workflow, text):
        errors.append(f"{workflow}: missing cancel-in-progress: true in a top-level concurrency block")
    # Per JOB, not per file: one job's timeout used to satisfy a check that read the whole file, so a
    # second job with no cap -- holding a hosted macOS slot until GitHub's six-hour default -- passed.
    for job, start, end in job_spans(lines):
        if "timeout-minutes" not in job_properties(lines, start, end):
            errors.append(f"{workflow}: job {job} missing per-job timeout")
    for forbidden in ("-large", "-xlarge"):
        if forbidden in text:
            errors.append(f"{workflow}: forbidden runner token {forbidden}")
    dispatch_only = workflow_triggers(lines) == {"workflow_dispatch"}
    for job, runner_value in job_runner_values(lines):
        if contains_runner_label(runner_value, "self-hosted"):
            if not dispatch_only:
                errors.append(
                    f"{workflow}: job {job} uses a self-hosted runner in a workflow "
                    "that is not workflow_dispatch-only",
                )
        elif not STANDARD_RUNNER.fullmatch(runner_value.strip().strip("'\"")):
            errors.append(
                f"{workflow}: job {job} runs on {runner_value.strip()!r}; only the standard hosted "
                "labels ubuntu-latest, ubuntu-<LTS version> and xcode-27 are allowed",
            )
    for name, start, end in job_spans(lines):
        env = job_properties(lines, start, end).get("env") or {}
        if isinstance(env, dict) and any("runner." in str(value) for value in env.values()):
            errors.append(f"{workflow}: job {name} env cannot use runner context; set it in a step after runner allocation")
    for action, ref in re.findall(r"uses:\s+([^@\s]+)@([^\s#]+)", text):
        if not re.fullmatch(r"[0-9a-f]{40}", ref):
            errors.append(f"{workflow}: {action} is not pinned to an immutable commit")
    # OBSERVED in core-ci run 36238393531: its required job downloaded every artifact by its own
    # attempt, so a "Re-run failed jobs" of one emulator leg could never go green -- the jobs it
    # left alone had uploaded under attempt 1. Checked in every workflow, not only the two known
    # aggregators, so a new aggregator cannot reintroduce it.
    errors.extend(discover_native_condition_errors(lines))
    errors.extend(discover_diagnostic_selector_errors(lines))
    errors.extend(discover_native_fixture_errors(lines))
    errors.extend(discover_ios_test_compile_errors(lines))
    errors.extend(discover_parity_artifact_path_errors(lines))
    errors.extend(partial_rerun_errors(workflow, lines))
    # core-ci's stale-evidence argument rests on its result check running before any download.
    # That was enforced only for apple-ci, and twelve edits to the real core-ci.yml that defeat it
    # were all accepted -- so the aggregator rules now apply to every evidence-reading job.
    errors.extend(aggregator_errors(workflow, lines))

# Every JUnit directory an Apple step writes must reach verify-parity-evidence, and every
# directory it reads must be written by a step. PR #65 failed apple-ci with "evidence test did not
# execute" for a test the same log showed passing: the macOS app-host target was the one Apple
# target with no swift-testing-junit call, so citing ANY test in it was unprovable by construction.
# Nothing failed until a FEATURES.yml row cited one, which is a 65-minute round trip away from the
# edit that caused it.
# Guarded on membership in the discovered set rather than on the path existing: this script is
# also run by tools/test-verify-ci-policy against synthetic single-workflow fixtures, where
# apple-ci.yml is legitimately absent. In the repository it is always in `workflows`.
apple_ci_path = Path(".github/workflows/apple-ci.yml")
apple_ci = apple_ci_path.read_text() if apple_ci_path in workflows else ""
# The write may live in a script the step invokes rather than inline in the YAML, and that
# extraction is not a style choice. A `run:` block containing a `${{ }}` expression is a TEMPLATE,
# and a template is capped far below a plain block -- MEASURED 2026-09-07: 29,212 characters WITH
# an expression is rejected, while 29,893 WITHOUT one loads. A rejected file creates no job at all,
# so apple-ci never appears as a check rather than failing visibly.
# (An earlier version of this comment blamed a plain size ceiling. That was wrong and was retracted
# once the counter-example was measured. It is corrected here rather than left to send the next
# reader looking for a limit that does not exist.)
#
# Extraction is GitHub's own remedy, so every check below reads the invoked scripts as well as the
# YAML. Be precise about what that buys: this is a TEXTUAL inventory of what the workflow and its
# scripts SAY, not proof that any line executed. A commented-out invocation is excluded, but a
# branch that never runs at runtime is still counted. Proving execution stays
# verify-parity-evidence's job.
def ci_script_invocations(text: str) -> set[Path]:
    """Every `tools/ci/` path named by a non-comment line of `text`.

    A `#` comment cannot invoke anything. Counting one made a retired script named only in a
    comment fail the run with "invokes ..., which does not exist".
    """
    return {
        Path(match)
        for line in text.splitlines()
        if not line.lstrip().startswith("#")
        for match in re.findall(r"tools/ci/[\w.-]+", line)
    }


# Discovery is TRANSITIVE: a script the workflow invokes may itself invoke another, and a
# one-level scan would leave the inner script's JUnit writes in neither `written` nor `read`.
# That was survivable while this was the only consumer of the set; it is not once a second rule
# (the step-ordering check) is built on top of it, because the second rule inherits the blind spot
# rather than introducing it, and nothing would point at the cause.
# The `seen` guard makes a cycle terminate rather than spin.
def invoked_scripts(text: str) -> list[Path]:
    invoked_set: set[Path] = set()
    frontier = ci_script_invocations(text)
    while frontier:
        script = frontier.pop()
        if script in invoked_set:
            continue
        invoked_set.add(script)
        if script.is_file():
            frontier |= ci_script_invocations(script.read_text()) - invoked_set
    return sorted(invoked_set)


invoked = invoked_scripts(apple_ci)
for script in invoked:
    if not script.is_file():
        errors.append(
            f".github/workflows/apple-ci.yml: invokes {script}, which does not exist",
        )
# Each source is kept SEPARATE rather than concatenated. The method-to-emission pairing further down
# is order-sensitive within a file, so joining the sources would let a trailing -only-testing in one
# file pair with the first emission in the next and report a mismatch that exists only at the seam.
sources: list[tuple[str, str]] = [(str(apple_ci_path), apple_ci)]
sources += [(str(script), script.read_text()) for script in invoked if script.is_file()]
searched = "".join(text for _, text in sources)
written = set(re.findall(r"\$RUNNER_TEMP/([\w-]+-junit)/", searched))
# Reads are searched in the SAME scope as writes. Scanning only the YAML here reported a directory
# that a script both wrote and passed on as "written but never passed" -- an asymmetry that turns a
# correct extraction into a false failure.
read = set(re.findall(r'"\$RUNNER_TEMP/([\w-]+-junit)"', searched))
for orphan in sorted(written - read):
    errors.append(
        f".github/workflows/apple-ci.yml: JUnit directory {orphan} is written but never passed "
        "to verify-parity-evidence, so evidence citing tests in it cannot be proven to have run",
    )
for missing in sorted(read - written):
    errors.append(
        f".github/workflows/apple-ci.yml: verify-parity-evidence reads {missing}, which no step "
        "writes",
    )

# spec §21.5: apple-ci is parallel macOS legs behind ONE required job, and that job is the only
# thing branch protection sees. Every property below is one whose loss would let a red or absent
# leg merge, or would break the evidence handoff only at the end of a 70-minute run.
APPLE_AGGREGATOR = "apple-ci"
# §21.5 gives connections one Mac/account job and three independent native device jobs, plus
# apple-release-compile, apple-core-native-test and the iOS, macOS and tvOS platform legs running
# in parallel with each other on the merge gate (2026-12-08), so Release compilation, native core
# tests and each platform's proofs never lengthen one another's wall time. Discover jobs remain
# sequenced behind conformance. Count each matrix member as one slot; the three platform legs make
# the measured maximum twelve.
MAX_APPLE_MACOS_JOBS = 12

def max_concurrent_macos_slots(dependencies, weights):
    """Maximum weighted antichain: dependency paths serialize jobs, including through Linux."""
    from itertools import combinations
    def ancestors(name, seen=frozenset()):
        if name in seen:raise ValueError("cyclic job dependencies")
        parents = dependencies.get(name, set())
        return parents | set().union(*(ancestors(p, seen | {name}) for p in parents))
    upstream = {name: ancestors(name) for name in weights}
    return max((sum(weights[n] for n in group)
                for size in range(len(weights) + 1)
                for group in combinations(weights, size)
                if all(a not in upstream[b] and b not in upstream[a]
                       for a, b in combinations(group, 2))), default=0)


def apple_matrix_values(job_lines: list[str]) -> dict[str, list[str]] | str | None:
    """An Apple leg's matrix as {key: [values]}, None for a leg without one, or why it is not read.

    Only the shape the handoff check reasons about: one key with a flow list of plain values.
    """
    for index, line in enumerate(job_lines):
        entry = mapping_entry(line)
        if entry is None or entry[1] != "matrix":
            continue
        rows = []
        for inner in job_lines[index + 1:]:
            if not inner.strip() or inner.lstrip().startswith("#"):
                continue
            inner_entry = mapping_entry(inner)
            if inner_entry is None or inner_entry[0] <= entry[0]:
                break
            rows.append(inner_entry)
        flow = re.fullmatch(r"\[\s*([\w-]+(?:\s*,\s*[\w-]+)*)\s*\]", rows[0][2].strip()) \
            if len(rows) == 1 else None
        if flow is None:
            return ("has a matrix the evidence handoff check does not read; use one key with a "
                    "flow list, such as `device: [ipad, iphone]`")
        return {rows[0][1]: [value.strip() for value in flow[1].split(",")]}
    return None


def parity_artifact_download_directory(patterns: list[str]) -> str:
    """A literal directory upload strips its parent; wildcard/multiple paths retain children."""
    if len(patterns) == 1 and re.fullmatch(r"\$\{\{ runner\.temp \}\}/[\w-]+-junit/?", patterns[0]):
        return patterns[0].rstrip('/')
    return '${{ runner.temp }}'


# spec §21.6, decided 2026-11-15 and amended 2026-12-07: the merge gate is core-ci, parity-gate
# and apple-ci's platform, release-compile and core-native-test legs -- every Apple app built in
# Debug and Release, the Kit tests, native Kotlin/SQLite core tests on core changes and a UI smoke.
# The full UI conformance runs on workflow_dispatch only (including before a PROD release). These
# are the properties whose loss would quietly undo that split.
# Each entry: the platform leg that runs it, and the selector. The three platform legs are
# independent jobs, so a selector is required in the one that owns it -- a leg that lost its
# whole build still has to fail the gate.
APPLE_SMOKE_SELECTORS = (
    ("apple-platform", "-only-testing:DulcetiOSUITests/DulcetiOSUITests/testIPhoneWindowUsesFullDisplay"),
    ("apple-platform", "-only-testing:DulcetiOSUITests/DulcetAccountConnectStatesUITests/testCredentialEntryClearsThePersistentActionDockOnIPhone"),
    ("apple-platform", "-only-testing:DulcetiOSUITests/DulcetiOSUITests/testTheFirstRunLibraryUsesOneVisibleNativeTitleOnIPhone"),
    ("apple-platform", "-only-testing:DulcetiOSUITests/DulcetiOSUITests/testCompactShellKeepsTheAlbumAndOpensNowPlayingFromTheBar"),
    ("apple-platform", "-only-testing:DulcetKitIOSTests"),
    ("apple-platform-macos", "-scheme DulcetKit-Package"),
    ("apple-platform-macos", "-scheme DulcetMac"),
    ("apple-platform-tvos", "-only-testing:DulcetKitTVOSTests"),
    ("apple-platform-tvos", "-scheme DulcetTV"),
)
# The legs the merge gate builds and tests on. Each must be planned, run when planned, and keep its
# smoke selectors unconditional.
APPLE_PLATFORM_LEGS = ("apple-platform", "apple-platform-macos", "apple-platform-tvos")
APPLE_RELEASE_COMPILE_SCHEMES = (
    ("DulcetMac", "generic/platform=macOS"),
    ("DulcetMacRelease", "generic/platform=macOS"),
    ("DulcetiOS", "generic/platform=iOS"),
    ("DulcetiOSRelease", "generic/platform=iOS"),
    ("DulcetTV", "generic/platform=tvOS"),
)
PLATFORM_PLAN = "${{ needs.apple-plan.outputs.platform == 'true' }}"
CORE_NATIVE_PLAN = "${{ needs.apple-plan.outputs.core_native == 'true' }}"
FULL_RUN_STEP = "${{ needs.apple-plan.outputs.conformance == 'true' }}"


def merge_gate_errors(apple_lines: list[str], tour_lines: list[str] | None) -> list[str]:
    errors = []
    where = ".github/workflows/apple-ci.yml"
    triggers = workflow_triggers(apple_lines)
    missing = {"pull_request", "push", "workflow_dispatch"} - triggers
    if missing:
        errors.append(f"{where}: must trigger on pull_request, push and workflow_dispatch; "
                      f"missing {sorted(missing)}")
    if "schedule" in triggers:
        errors.append(f"{where}: must not declare a schedule trigger; the full UI suite runs on "
                      "dispatch only (spec §21.6)")
    group = next((nested_mapping(apple_lines, index, 0, len(apple_lines)).get("group", "")
                  for index, line in enumerate(apple_lines)
                  if mapping_entry(line) == (0, "concurrency", "")), "")
    if "github.event_name" not in group:
        errors.append(f"{where}: the concurrency group must include github.event_name, so a merge cannot "
                      "cancel a release's full dispatch on main")
    if tour_lines is not None and "schedule" in workflow_triggers(tour_lines):
        errors.append(".github/workflows/apple-design-tour.yml: must not declare a schedule trigger; "
                      "the design tour runs on dispatch only (spec §21.6)")
    spans = {name: (start, end) for name, start, end in job_spans(apple_lines)}
    leg_steps = {}
    for leg in APPLE_PLATFORM_LEGS:
        if leg not in spans:
            errors.append(f"{where}: the merge gate's {leg} job is missing")
            continue
        start, end = spans[leg]
        if job_properties(apple_lines, start, end).get("if") != PLATFORM_PLAN:
            errors.append(f"{where}: {leg} must run exactly when the plan says `platform`, "
                          f"`if: {PLATFORM_PLAN}`")
        steps = job_steps(apple_lines, start, end)
        leg_steps[leg] = steps
        for step in steps:
            condition = str(step.get("if", ""))
            if "needs.apple-plan.outputs" in condition and condition != FULL_RUN_STEP:
                errors.append(f"{where}: {leg} step {step.get('name', '?')!r} reads the plan in its "
                              f"condition; a full-run-only step uses exactly `if: {FULL_RUN_STEP}`")
    for leg, selector in APPLE_SMOKE_SELECTORS:
        steps = leg_steps.get(leg, [])
        unconditional = "\n".join(str(step.get("run", "")) for step in steps
                                  if "if" not in step and "continue-on-error" not in step)
        if not re.search(re.escape(selector) + r"(?![\w/-])", unconditional):
            errors.append(f"{where}: {leg} must run `{selector}` in an unconditional step; it is "
                          "part of the merge gate's build, Kit tests and UI smoke (spec §21.6)")
    if "apple-release-compile" not in spans:
        errors.append(f"{where}: the merge gate's apple-release-compile job is missing")
    else:
        rel_start, rel_end = spans["apple-release-compile"]
        rel_props = job_properties(apple_lines, rel_start, rel_end)
        if rel_props.get("if") != PLATFORM_PLAN:
            errors.append(f"{where}: apple-release-compile must run exactly when the plan says `platform`, "
                          f"`if: {PLATFORM_PLAN}`")
        if listed(rel_props.get("needs")) != ["apple-plan"]:
            errors.append(f"{where}: apple-release-compile must need only [apple-plan] so it runs in "
                          f"parallel with apple-platform; found {listed(rel_props.get('needs'))}")
        compiled: set[tuple[str, str]] = set()
        for step in job_steps(apple_lines, rel_start, rel_end):
            if "if" in step or str(step.get("continue-on-error", "false")) != "false":
                continue
            for words in direct_commands(str(step.get("run", ""))):
                if words[:2] != ["xcodebuild", "build"]:
                    continue
                if "CODE_SIGNING_ALLOWED=NO" not in words:
                    continue
                def flag(name: str) -> str | None:
                    return words[words.index(name) + 1] if name in words and words.index(name) + 1 < len(words) else None
                if flag("-configuration") == "Release":
                    scheme, destination = flag("-scheme"), flag("-destination")
                    if scheme and destination:
                        compiled.add((scheme, destination))
        for scheme, destination in APPLE_RELEASE_COMPILE_SCHEMES:
            if (scheme, destination) not in compiled:
                errors.append(f"{where}: apple-release-compile must build scheme `{scheme}` for "
                              f"`{destination}` in Release with CODE_SIGNING_ALLOWED=NO in an "
                              "unconditional step")
    if "apple-core-native-test" not in spans:
        errors.append(f"{where}: the merge gate's apple-core-native-test job is missing")
    else:
        native_start, native_end = spans["apple-core-native-test"]
        native_props = job_properties(apple_lines, native_start, native_end)
        if native_props.get("if") != CORE_NATIVE_PLAN:
            errors.append(f"{where}: apple-core-native-test must run exactly when the plan says "
                          f"`core_native`, `if: {CORE_NATIVE_PLAN}`")
        if listed(native_props.get("needs")) != ["apple-plan"]:
            errors.append(f"{where}: apple-core-native-test must need only [apple-plan] so it runs "
                          f"in parallel with apple-platform; found {listed(native_props.get('needs'))}")
        native_unconditional = "\n".join(
            str(step.get("run", ""))
            for step in job_steps(apple_lines, native_start, native_end)
            if "if" not in step and str(step.get("continue-on-error", "false")) == "false"
        )
        if ":core:macosArm64Test" not in native_unconditional:
            errors.append(f"{where}: apple-core-native-test must run `:core:macosArm64Test` in an "
                          "unconditional step")
    return errors


# spec §21.6 (2026-12-24): a push to main may rest on its pull request's checks for the same tree. The
# one thing that can say so is the plan job's `proved` step, which runs on a push to main and nowhere
# else; every other event leaves its output empty, and an empty output runs everything. So a pull
# request cannot skip a leg this way as long as each piece below is exactly this.
# Each entry: check, plan job, plan outputs, and the jobs held to the first output.
PROVED_STEP = {"id": "proved", "continue-on-error": "true",
               "if": "${{ github.event_name == 'push' && github.ref == 'refs/heads/main' }}"}
REUSED = "${{ steps.proved.outputs.reused }}"
NOT_REUSED = "${{ steps.proved.outputs.reused == '' }}"
PLANNED_UNLESS_REUSED = "${{ steps.proved.outputs.reused != '' && 'false' || steps.plan.outputs.%s }}"
REUSE = (
    ("core-ci", "core-plan", {"legs": NOT_REUSED, "reused": REUSED}, "",
     ("core-build", "conformance-env-linux", "android-emulator")),
    ("parity-gate", "parity-plan", {"checks": NOT_REUSED, "reused": REUSED}, "", ("parity-checks",)),
    ("apple-ci", "apple-plan", {"platform": PLANNED_UNLESS_REUSED % "platform",
                                "core_native": PLANNED_UNLESS_REUSED % "core_native", "reused": REUSED},
     ' "$PLATFORM_LEGS" "$CORE_NATIVE_LEG"',
     ("apple-platform", "apple-platform-macos", "apple-platform-tvos", "apple-release-compile")),
)
APPLE_REUSE_LEGS = {
    "PLATFORM_LEGS": "${{ steps.plan.outputs.platform == 'true' && 'apple-platform apple-platform-macos "
                     "apple-platform-tvos apple-release-compile' || '' }}",
    "CORE_NATIVE_LEG": "${{ steps.plan.outputs.core_native == 'true' && 'apple-core-native-test' || '' }}",
}


def reuse_errors(texts: dict[str, str]) -> list[str]:
    errors = []
    for name, text in texts.items():
        lines = text.splitlines()
        rule = next((rule for rule in REUSE if name == f"{rule[0]}.yml"), None)
        callers = [(job, step) for job, start, end in job_spans(lines) for step in job_steps(lines, start, end)
                   if "proved_tree" in str(step.get("run", "")) or step.get("id") == "proved"]
        if rule is None:
            if callers:
                errors.append(f".github/workflows/{name}: only core-ci, parity-gate and apple-ci may reuse a "
                              "pull request's checks (spec §21.6)")
            continue
        check, plan_job, outputs, arguments, held = rule
        where = f".github/workflows/{name}"
        spans = {job: (start, end) for job, start, end in job_spans(lines)}
        props = {job: job_properties(lines, *span) for job, span in spans.items()}
        command = f'python3 tools/proved_tree.py {check}{arguments} >> "$GITHUB_OUTPUT"'
        environment = {"GITHUB_TOKEN": "${{ github.token }}", **(APPLE_REUSE_LEGS if check == "apple-ci" else {})}
        if ([job for job, _ in callers] != [plan_job] or callers[0][1].get("run") != command
                or callers[0][1].get("env") != environment
                or any(callers[0][1].get(key) != value for key, value in PROVED_STEP.items())):
            errors.append(f"{where}: {plan_job} must hold the one `proved` step, running exactly `{command}` "
                          "with the job token, on a push to main only; no other event may reuse a result")
        plan = props.get(plan_job, {})
        plan_outputs = plan.get("outputs") if isinstance(plan.get("outputs"), dict) else {}
        for output, value in outputs.items():
            if plan_outputs.get(output) != value:
                errors.append(f"{where}: {plan_job} output {output} must be exactly `{value}`, so everything "
                              "runs unless the `proved` step named a pull request head")
        if plan.get("permissions") != {"contents": "read", "checks": "read", "pull-requests": "read"}:
            errors.append(f"{where}: {plan_job} needs exactly contents, checks and pull-requests, read only")
        condition = f"${{{{ needs.{plan_job}.outputs.{next(iter(outputs))} == 'true' }}}}"
        for job in held:
            if props.get(job, {}).get("if") != condition:
                errors.append(f"{where}: {job} must run exactly `if: {condition}`; it runs on every pull "
                              "request" + (" with an Apple input" if check == "apple-ci" else ""))
    return errors


VERIFY_CALL = re.compile(r"(?m)^\s*(?:-\s+)?(?:run:\s*)?python3\s+tools/verify-parity-evidence\b")
# Applies to the repository, where both apple-ci and apple-design-tour are dispatch-only for full
# runs; the synthetic fixtures in tools/test-verify-ci-policy have no tour.
_tour = Path(".github/workflows/apple-design-tour.yml")
if apple_ci and _tour in workflows:
    errors.extend(merge_gate_errors(apple_ci.splitlines(), _tour.read_text().splitlines()))
    errors.extend(reuse_errors({workflow.name: workflow.read_text() for workflow in workflows}))
if apple_ci:
    apple_lines = apple_ci.splitlines()
    apple_jobs = {name: (start, end) for name, start, end in job_spans(apple_lines)}
    apple_runners = dict(job_runner_values(apple_lines))
    macos_jobs = sorted(name for name in apple_jobs
                        if re.match(r"(?:macos-|xcode-27$)", apple_runners.get(name, "").strip()))

    def macos_slots(name: str) -> int:
        start, end = apple_jobs[name]
        values = apple_matrix_values(apple_lines[start + 1:end])
        return len(next(iter(values.values()))) if isinstance(values, dict) else 1

    dependencies = {name: set(listed(job_properties(apple_lines, *span).get("needs")))
                    for name, span in apple_jobs.items()}
    try:
        slots = max_concurrent_macos_slots(dependencies, {n: macos_slots(n) for n in macos_jobs})
    except ValueError as error:
        errors.append(f"{apple_ci_path}: {error}")
        slots = 0
    if slots > MAX_APPLE_MACOS_JOBS:
        errors.append(
            f"{apple_ci_path}: {slots} macOS slots across {macos_jobs}; at most "
            f"{MAX_APPLE_MACOS_JOBS} per run (spec §21.5), because every job and every matrix "
            "member holds a hosted slot",
        )
    legs = sorted(set(apple_jobs) - {APPLE_AGGREGATOR})

    def job_text(name: str) -> str:
        start, end = apple_jobs[name]
        return "\n".join(line for line in apple_lines[start:end]
                         if not line.lstrip().startswith("#"))

    def job_scope(name: str) -> str:
        text = job_text(name)
        return text + "".join(script.read_text() for script in invoked_scripts(text)
                              if script.is_file())

    # Where each JUnit directory a leg writes comes from: its own YAML ("inline"), or a
    # `tools/ci/` script it invokes, keyed by (script, first argument). The proof scripts dispatch
    # on that argument and spell each mode's directories out, which is what lets two legs share a
    # script -- one running its macOS mode, the other its iPadOS mode -- without sharing a
    # directory. A textual scan of the whole script cannot tell those modes apart, so the
    # collision rule below reasons about invocations instead.
    def script_scope(script: Path) -> str:
        if not script.is_file():
            return ""
        text = script.read_text()
        return text + "".join(inner.read_text() for inner in invoked_scripts(text)
                              if inner != script and inner.is_file())

    def junit_sources(name: str) -> set[tuple[str, object]]:
        text = job_text(name)
        found: set[tuple[str, object]] = {
            (directory, "inline")
            for directory in re.findall(r"\$RUNNER_TEMP/([\w-]+-junit)/", text)}
        for script, mode in re.findall(r"(tools/ci/[\w.-]+)(?:[ \t]+([^\s\\;|&]+))?", text):
            for directory in re.findall(r"\$RUNNER_TEMP/([\w-]+-junit)/",
                                        script_scope(Path(script))):
                found.add((directory, (script, mode)))
        return found

    if APPLE_AGGREGATOR not in apple_jobs:
        errors.append(
            f"{apple_ci_path}: the required aggregator job {APPLE_AGGREGATOR} is missing; branch "
            "protection requires a check with exactly that name",
        )
        aggregator_steps: list[dict[str, object]] = []
    else:
        # The aggregator's own gate -- its name, if: always(), needing and testing every leg before
        # any download, the verify call's position and the absence of escape hatches -- is checked
        # for every workflow by aggregator_errors(). What stays here is apple-ci's evidence handoff.
        start, end = apple_jobs[APPLE_AGGREGATOR]
        aggregator_steps = job_steps(apple_lines, start, end)

    # Evidence is verified in the required job, and only there: FEATURES.yml cites job apple-ci,
    # and verify-parity-evidence resolves citations against GITHUB_JOB.
    for leg in legs:
        if VERIFY_CALL.search(job_text(leg)):
            errors.append(
                f"{apple_ci_path}: leg {leg} calls verify-parity-evidence; evidence is resolved in "
                f"the required {APPLE_AGGREGATOR} job, which FEATURES.yml cites",
            )

    # The handoff. A JUnit directory written on one machine is read on another only if the leg
    # uploads it, the aggregator downloads it to the path the verify call reads, and the download
    # names the attempt that produced it. Each break here fails only after both legs have run.
    downloads = [step for step in aggregator_steps
                 if str(step.get("uses", "")).startswith("actions/download-artifact@")]
    download_names = {expression(str((step.get("with") or {}).get("name", ""))):
                      expression(str((step.get("with") or {}).get("path", "")))
                      for step in downloads}
    writers: dict[str, list[tuple[str, object]]] = {}
    produced: dict[str, str] = {}
    for leg in legs:
        start, end = apple_jobs[leg]
        leg_steps = job_steps(apple_lines, start, end)
        leg_outputs = job_properties(apple_lines, start, end).get("outputs") or {}
        # Who reports an attempt: a plain leg, through `attempt`; a matrix leg, each member through
        # its own guarded output (attempt_output_bindings), since a matrix combines its members'
        # outputs into one set. Each member is (its matrix bindings, the output naming its attempt).
        matrix_values = apple_matrix_values(apple_lines[start + 1:end])
        members: list[tuple[dict[str, object], str]] = []
        if matrix_values is None:
            members.append(({}, "attempt"))
        elif isinstance(matrix_values, str):
            errors.append(f"{apple_ci_path}: leg {leg} {matrix_values}")
        else:
            reported: dict[str, str] = {}
            if isinstance(leg_outputs, dict):
                for output, value in leg_outputs.items():
                    bindings = attempt_output_bindings(str(value), True)
                    if isinstance(bindings, dict) and len(bindings) == 1:
                        reported[str(next(iter(bindings.values())))] = output
            key = next(iter(matrix_values))
            for value in matrix_values[key]:
                if value not in reported:
                    errors.append(
                        f"{apple_ci_path}: matrix leg {leg} has no attempt output guarded to "
                        f"matrix.{key} == '{value}', so the aggregator cannot name that member's "
                        "artifact",
                    )
                    continue
                members.append(({f"matrix.{key}": value}, reported[value]))

        def member_name(name: str, bindings: dict[str, object]) -> str:
            name = name.replace("${{ github.job }}", leg)
            for context, value in bindings.items():
                name = name.replace(f"${{{{ {context} }}}}", str(value))
            return name

        for step in leg_steps:
            if str(step.get("uses", "")).startswith("actions/upload-artifact@"):
                name = expression(str((step.get("with") or {}).get("name", "")))
                for bindings, output in members:
                    produced[member_name(name, bindings).replace(
                        "${{ github.run_attempt }}",
                        f"${{{{ needs.{leg}.outputs.{output} }}}}")] = leg
        written_here = set(re.findall(r"\$RUNNER_TEMP/([\w-]+-junit)/", job_scope(leg)))
        for directory, source in junit_sources(leg):
            writers.setdefault(directory, []).append((leg, source))
        if not written_here:
            continue
        if matrix_values is None and expression(str(
                leg_outputs.get("attempt", "") if isinstance(leg_outputs, dict) else "")) \
                != "${{ github.run_attempt }}":
            errors.append(
                f"{apple_ci_path}: leg {leg} writes parity evidence but has no output "
                "attempt: ${{ github.run_attempt }}, so the aggregator cannot name the artifact a "
                "re-run of failed jobs left in place",
            )
        for bindings, output in members:
            suffix = "".join(f"-{value}" for value in bindings.values())
            evidence_name = (f"dulcet-apple-parity-evidence-{leg}{suffix}-${{{{ github.run_id }}}}-"
                             f"${{{{ github.run_attempt }}}}")
            uploads = [step for step in leg_steps
                       if str(step.get("uses", "")).startswith("actions/upload-artifact@")
                       and member_name(expression(str((step.get("with") or {}).get("name", ""))),
                                       bindings) == evidence_name]
            patterns = [line.strip() for step in uploads
                        for line in str((step.get("with") or {}).get("path", "")).splitlines()]
            for directory in sorted(written_here):
                if not any(pattern.startswith("${{ runner.temp }}/")
                           and fnmatch.fnmatchcase(directory, pattern.split("/", 1)[1])
                           for pattern in patterns):
                    errors.append(
                        f"{apple_ci_path}: leg {leg} writes JUnit directory {directory} but no "
                        f"upload named {evidence_name} carries it to {APPLE_AGGREGATOR}",
                    )
            wanted = (f"dulcet-apple-parity-evidence-{leg}{suffix}-${{{{ github.run_id }}}}-"
                      f"${{{{ needs.{leg}.outputs.{output} }}}}")
            download_directory = parity_artifact_download_directory(patterns)
            if download_names.get(wanted) != download_directory:
                errors.append(
                    f"{apple_ci_path}: {APPLE_AGGREGATOR} must download {wanted} to "
                    f"{download_directory}, where the verify call reads the JUnit directories",
                )
    # Two legs may reach one directory's text only through ONE shared script that they invoke
    # with different first arguments, and only when that script spells the directory out exactly
    # once, so a single mode writes it. Anything else -- the directory in a leg's own YAML, two
    # scripts, the same mode in two legs, or the directory spelled twice -- is a collision. What
    # this cannot see: a write in such a script that runs whatever the mode is. The scripts keep
    # every write inside its mode's branch; verify-parity-evidence still proves what executed.
    for directory, found in sorted(writers.items()):
        owners = sorted({leg for leg, _ in found})
        if len(owners) < 2:
            continue
        pairs = {source for _, source in found if source != "inline"}
        scripts = {script for script, _ in pairs}
        shared_mode = any(len({leg for leg, source in found if source == pair}) > 1
                          for pair in pairs)
        separated = (
            all(source != "inline" for _, source in found)
            and len(scripts) == 1
            and not shared_mode
            and script_scope(Path(next(iter(scripts)))).count(f"$RUNNER_TEMP/{directory}/") == 1
        )
        if not separated:
            errors.append(
                f"{apple_ci_path}: JUnit directory {directory} is written by {owners}; one "
                "download would overwrite the other",
            )
    for name, path in sorted(download_names.items()):
        if "${{ github.run_attempt }}" in name:
            errors.append(
                f"{apple_ci_path}: {APPLE_AGGREGATOR} downloads {name} by its OWN attempt; a "
                "re-run of failed jobs does not re-run the leg that produced it",
            )
        elif name not in produced:
            errors.append(
                f"{apple_ci_path}: {APPLE_AGGREGATOR} downloads {name}, which no leg uploads",
            )

# The directory wiring above is necessary and was not sufficient. verify-parity-evidence matches on
# (class, method), and the macOS emissions passed the TARGET name DulcetMacTests where the evidence
# rows cite the CLASS name DulcetMacAccountConnectAppTest. Every file was written, every directory
# was read, and the run still failed with "evidence test did not execute" plus
# nearby=['DulcetMacTests/librarySync...'] -- the method matched and the class did not.
#
# So: every non-conformance class that a FEATURES.yml row cites for apple-ci must be emitted under
# exactly that name by some swift-testing-junit call. Conformance classes are excluded because their
# JUnit comes from the Gradle core-conformance result directories, not from this workflow.
#
# 🚨 Both scans below read `sources`, not the YAML alone. They previously read only the YAML, so
# moving an emission into tools/ci/ silently removed it from their input -- MEASURED 2026-09-08:
# emitting the macOS library-sync JUnit under the target name instead of the cited class was
# rejected before the extraction and ACCEPTED after it. Extraction must never be able to retire a
# check by relocating the thing it checks.
if apple_ci:
    emitted_classes: set[str] = set()
    for _, source in sources:
        source_lines = source.splitlines()
        for index, line in enumerate(source_lines):
            if "tools/swift-testing-junit" not in line:
                continue
            # bundle path, output path, then the class name -- each on its own continued line
            for offset in range(1, 6):
                if index + offset >= len(source_lines):
                    break
                candidate = source_lines[index + offset].strip()
                if candidate.endswith("\\"):
                    continue
                if re.fullmatch(r"[A-Za-z_][\w.]*", candidate):
                    emitted_classes.add(candidate)
                break
    try:
        feature_document = json.loads(Path("FEATURES.yml").read_text())
    except (OSError, ValueError):
        feature_document = None
    if feature_document is not None:
        for feature in feature_document.get("features", []):
            for platform, cell in (feature.get("platforms") or {}).items():
                for row in cell.get("evidence") or []:
                    if row.get("workflow") != "apple-ci":
                        continue
                    cited = row.get("test", "").split("/")[0]
                    if not cited or "ConformanceTest" in cited:
                        continue
                    if cited not in emitted_classes:
                        errors.append(
                            f".github/workflows/apple-ci.yml: {feature['id']}/{platform} cites "
                            f"{cited}, which no swift-testing-junit call emits under that name; "
                            "verify-parity-evidence matches on the class, not the target",
                        )

        # Emitting the cited class SOMEWHERE is necessary and not sufficient. Measured: reverting
        # one of three macOS emissions to the target name left this file passing, because the other
        # two still emitted the cited name -- while the bundle actually holding the cited test wrote
        # unusable evidence. Pair every cited name with the selector and emission for THAT method.
        # Shared methods may also emit uncited platform aliases; those make no evidence claim.
        #
        # Deliberately not "emitted name == Swift class": this repository legitimately cites some
        # tests by TARGET (DulcetKeychainIOSTests) where the Swift class is different
        # (DulcetKeychainAttributeTests). What must agree is the emission and the citation.
        cited_classes_by_method: dict[str, set[str]] = {}
        for feature in feature_document.get("features", []):
            for cell in (feature.get("platforms") or {}).values():
                for row in cell.get("evidence") or []:
                    if row.get("workflow") != "apple-ci":
                        continue
                    parts = row.get("test", "").split("/")
                    if len(parts) == 2 and "ConformanceTest" not in parts[0]:
                        cited_classes_by_method.setdefault(parts[1], set()).add(parts[0])
        resolved_associations = set().union(*(
            method_emission_associations(source, cited_classes_by_method)
            for _, source in sources
        ))
        for label, source in sources:
            source_lines = source.splitlines()
            # Reset per source: a method left pending at the end of one file must not pair with an
            # emission at the top of the next.
            pending_method: str | None = None
            for index, line in enumerate(source_lines):
                stripped = line.strip()
                only = re.search(r"-only-testing:[\w.]+/[A-Za-z_][\w.]*/([A-Za-z_]\w*)", stripped)
                if only:
                    pending_method = only.group(1)
                    continue
                if "tools/swift-testing-junit" not in stripped:
                    continue
                method, pending_method = pending_method, None
                allowed = cited_classes_by_method.get(method or "")
                if not allowed:
                    continue
                for offset in range(1, 6):
                    if index + offset >= len(source_lines):
                        break
                    candidate = source_lines[index + offset].strip()
                    if candidate.endswith("\\"):
                        continue
                    # A shared suite can emit other platform aliases before those cells are
                    # promoted or cite this method. Those emissions make no FEATURES claim.
                    # Every cited alias must still have its own resolved selector/emission pair;
                    # emitting that alias for another method cannot satisfy this requirement.
                    unresolved = {name for name in allowed if (name, method) not in resolved_associations}
                    if candidate not in allowed and unresolved:
                        errors.append(
                            f"{label}: the JUnit for {method} is emitted as "
                            f"{candidate!r}, but FEATURES.yml cites it as "
                            f"{sorted(allowed)}; verify-parity-evidence matches on that name",
                        )
                    break

        for method, classes in sorted(cited_classes_by_method.items()):
            for cited in sorted(classes):
                if (cited, method) not in resolved_associations:
                    errors.append(
                        f".github/workflows/apple-ci.yml: required method/emission association "
                        f"{cited}/{method} cannot be resolved in any source; require a recognizable "
                        "selector followed by its swift-testing-junit emission (no silent skip)",
                    )


# The regeneration step is the keystone of the PROD guard (spec §22.3, §22.6): it is what makes every
# committed Xcode file the pinned XcodeGen's output, so a hand edit cannot put a server into PROD alone.
# A `|| true`, a `continue-on-error`, an `if:` or its deletion would each leave every other check
# green, so the step is pinned here exactly: this command, alone, unconditional, in a macOS leg the
# required apple-ci job needs (unconditional or run on its plan, spec §21.6), on pull requests. Applies wherever an Apple project exists.
REGENERATION_STEP = "python3 tools/verify_xcodegen_regeneration"
if Path("apple/project.yml").is_file():
    apple_lines = apple_ci.splitlines() if apple_ci else []
    spans = {name: (start, end) for name, start, end in job_spans(apple_lines)}
    runners = dict(job_runner_values(apple_lines))
    aggregator_needs = listed(job_properties(apple_lines, *spans["apple-ci"]).get("needs")) if "apple-ci" in spans else []
    gating_legs = [
        name for name, (start, end) in spans.items()
        if name in aggregator_needs
        and re.match(r"(?:macos-|xcode-27$)", runners.get(name, "").strip())
        and "continue-on-error" not in (props := job_properties(apple_lines, start, end))
        # A leg run when the plan says so still gates (spec §21.6): every generated Xcode file is an
        # Apple input, so a pull request touching one plans the leg, and a release needs a full run.
        and ("if" not in props or plan_condition(str(props["if"]), props.get("needs")) is not None)
    ]
    regenerates = any(
        not {"if", "continue-on-error", "shell", "working-directory"} & set(step)
        and str(step.get("run", "")).strip() == REGENERATION_STEP
        for name in gating_legs
        for step in job_steps(apple_lines, *spans[name])
    )
    if not Path("tools/verify_xcodegen_regeneration").is_file() or not regenerates \
            or "pull_request" not in workflow_triggers(apple_lines):
        errors.append(f".github/workflows/apple-ci.yml: must run exactly `{REGENERATION_STEP}` as its own "
                      "unconditional step (no if:, continue-on-error, shell or working-directory) in a macOS leg "
                      "the required apple-ci job needs, on pull requests; it is what keeps a hand edit to a "
                      "generated Xcode file out of PROD (spec §22.3)")

# A control that no workflow names never runs. There is no glob runner here -- every control is
# wired by an explicit `run: python3 tools/test-<name>` line -- so an unwired control is INERT while
# looking exactly like a gate: executable, carrying its own positive and negative controls, printing
# PASS when a person runs it by hand. MEASURED 2026-09-08: three of thirty-nine controls were
# orphaned this way, and one of the three was also asserting the wrong thing. Repairing that one's
# assertion alone would have read as a complete fix and changed nothing, because two independent
# reasons kept the defect alive and each was sufficient on its own.
#
# ➡️ "Is it wired?" is the FIRST question about a control, before "what does it assert?" -- the
# second is moot without the first.
wired_controls = set().union(*(
    blocking_controls(step)
    for workflow in workflows
    for step in workflow_run_steps(workflow.read_text())
))
# rglob, not glob: a non-recursive sweep lets relocation retire a check silently. Moving a wired
# control into tools/ci/ and dropping its invocation removed it from CI entirely while this gate
# still printed "CI policy valid" -- and tools/ci/ is exactly where this repository has already
# relocated a check for real, which is what the extraction defect above was. A sweep that only
# looks where controls used to live cannot answer the question it was added to answer.
# MEASURED: recursive and non-recursive both find 42 files today, so this closes the hole at no
# cost in false positives.
for control in sorted(Path("tools").rglob("test-*")):
    if control.is_file() and str(control) not in wired_controls:
        errors.append(
            f"{control}: no workflow invokes this control as a blocking command; "
            "require a direct run command with failure propagation and no conditional wrapper",
        )

core_ci = Path(".github/workflows/core-ci.yml").read_text()
for required in (
    "python3 tools/migration_gate.py",
    ":core:verifySqlDelightMigration",
):
    if required not in core_ci:
        errors.append(f".github/workflows/core-ci.yml: missing database gate {required}")

if errors:
    print("\n".join(errors), file=sys.stderr)
    raise SystemExit(1)
print(f"CI policy valid across {len(workflows)} workflows")
