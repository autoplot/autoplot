# Experimental static member completion

Overlay org/ onto the supplied JythonSupport source tree. Enable with `-Dautoplot.staticCompletions=true` or `from java.lang import System; System.setProperty("autoplot.staticCompletions", "true")`. Clear the property to restore legacy behavior. Default is legacy.

Only METHOD_NAME queries change. Unknown types, class references, Python-native types, arrays, parse failures and zero matches fall back to the original implementation, including its existing safe-completion setting. URI, imports, names and command argument dispatch are unchanged. The static analyzer already has a getDataSet return hint; its existing environment and inference are reused. The legacy simplifier is untouched. Static results do not execute user source; fallback may.

Try Ctrl+Space after the final dot or partial member in each example (separate scripts):

```python
ds = getDataSet('https://example.invalid/data.cdf')
ds.sl
```

```python
def f():
    ds = getDataSet('https://example.invalid/data.cdf')
    ds.sl
```

```python
dom.plots[0].xaxis.ra
```

```python
getDataSet('https://
```

Compare legacy and static modes. The last example should dispatch unchanged.

Limitations: application context only; current line replaced with pass, so same-line assignments and multiline expressions are not handled. Reflection does not yet enumerate dynamic adapter members; a nonempty static result can omit legacy candidates. No full Autoplot build was available. Standalone tests cover reflection and source preparation, not integrated inference or UI.

Version 2: adds definitely assigned function-local name completions, including parameters,
using the static analyzer's flow state. Legacy name completions still run, with duplicate
local names suppressed. Existing property switch remains unchanged. The new
StaticLocalCompletionTest requires the full Autoplot classpath and has not been run here.
Outer closure names and possibly assigned names are not added by this revision.

V3: supplement names inside module-level loops and infer simple iterator element types (range, homogeneous literal lists/tuples, arrays, strings, QDataSet). Iterator inference is restricted to completion queries. Added two regression cases; integration tests not run. Legacy simplifier unchanged.

Version 4: completion-only call-site inference for direct module-level calls, including loops. Full source suffix retained. Conflicting observed types yield unknown. Integration tests not run (missing dependencies).

## Version 5
The property also selects SimplifyScriptSupport.simplifyScriptToCompletionsStatic.
The editor passes the full source and caret, retaining the legacy executable prefix
for imports, documentation and special functions. The alternate output appends
inferred local types as comments and guarded Java class imports using __CLASSTYPE.
The one-argument public method dispatches too, treating EOF as the caret; callers
with a real caret should use the explicit overload. No changes to URI handlers.
This is a hybrid, not yet a replacement for legacy script transformation.
Integration has not been compiled or run against the Autoplot classpath.

Version 6: EditorTextPane.showCompletionsView passes the full source and caret to static simplification when no selection is active. Explicit selections remain isolated. Added a simplified-script regression assertion; integration tests not run.

## Version 8
Experimental dictionary string-key tracking for completion queries; legacy type-marker assignments for names present in the static inventory are removed before static hints are appended. Other legacy setup remains, so this is not a fully independent simplifier. Dictionary tracking is deliberately limited; calls clear entry information, and alias/escape analysis is incomplete. Added regression checks for the reported dictionary example and unknown keys. Integrated tests not run (Autoplot classpath unavailable).

## Version 9
Completion-only Java override parameter inference, using matching inherited public/protected method signatures. Ambiguous overload parameter types remain unknown. A second evidence pass visits function and method bodies and propagates direct calls to visible functions. This is bounded, not a general fixed-point solver; lexical rebinding and dynamic dispatch remain limitations. Includes the supplied drag-renderer example and regression checks. Integrated compilation/tests require the Autoplot classpath and were not run here.

## Version 11
Completion-only Graphics to Graphics2D refinement in inherited callback hints and member discovery. This intentionally assumes Java2D even for other Graphics receivers. Added standalone reflection checks and strengthened drag callback regression. Integrated tests not run.

Version 12: normalize simple standalone member contexts in experimental mode; optional stderr trace via autoplot.staticCompletions.trace=true. Added actual drag script inference/member regression (run from ZIP root). Full integration not compiled or tested.

Version 13: promote Graphics at the static query boundary for both name and member inference; normalize simple member context even when legacy context is null. Added diagnostic and exact receiver regression assertions. Integrated tests not run.

Version 16 (solstice): completion-only QDataSet property and arithmetic hints,
getParam scalar default inference, and ignore custom Java BeanInfo classes.
Existing QDataSet indexing, DOM bean property inference and isinstance narrowing
are retained. Datum adapter member completion and broader safety audit remain open.
Standalone Jython tests distributed separately. Integrated build not verified.

Version 22: literal string getParam enumerations (list or dictionary `values`)
are tracked in flow state and used for equality/inequality and default-value
completions. Invalid literal comparisons/defaults use existing warning rendering.
Completion currently requires a parseable full script and a caret at the end of
string contents, before the closing quote. No constraint expression is executed.
Numeric/mixed enumerations, formatted constraints and global/cross-scope value
inference are not supported. Existing URI dispatch remains available when no
enumeration context is recognized.

Version 24: restrict the legacy name-conflict channel to non-callable predefined function names. Other diagnostics remain in AnalysisResult for the editor.

Version 25: use document offsets and logical lines for enum dispatch; preserve corrected legacy method.

Version 26: whole-string enumeration replacement in editor; legacy prefix API retained.
