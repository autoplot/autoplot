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
