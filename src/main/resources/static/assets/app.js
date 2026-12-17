// The page of the validator service: sends the resource in the editor to $validate and shows the
// returned OperationOutcome as a table. Plain JavaScript, no framework and no build step.
// All URLs are relative, so the page also works behind a reverse proxy with a path prefix.
(function () {
  "use strict";

  var EXTENSION = "http://hl7.org/fhir/StructureDefinition/operationoutcome-";
  var SEVERITY_ORDER = ["fatal", "error", "warning", "information"];
  var EXAMPLE = [
    "{",
    '  "resourceType": "Patient",',
    '  "id": "example",',
    '  "identifier": [',
    "    {",
    '      "system": "http://example.org/fhir/sid/patient-number",',
    '      "value": "12345"',
    "    }",
    "  ],",
    '  "name": [',
    "    {",
    '      "family": "Example",',
    '      "given": ["Anna"]',
    "    }",
    "  ],",
    '  "gender": "female",',
    '  "birthDate": "1980-13-01"',
    "}",
    "",
  ].join("\n");

  var byId = function (id) {
    return document.getElementById(id);
  };

  /** Creates an element; children are nodes or strings, which become text (never HTML). */
  function element(tag, attributes, children) {
    var node = document.createElement(tag);
    Object.keys(attributes || {}).forEach(function (name) {
      if (attributes[name] === false || attributes[name] == null) return;
      if (name === "class") node.className = attributes[name];
      else node.setAttribute(name, attributes[name] === true ? "" : attributes[name]);
    });
    (children || []).forEach(function (child) {
      if (child == null) return;
      node.appendChild(typeof child === "string" ? document.createTextNode(child) : child);
    });
    return node;
  }

  function show(node, visible) {
    node.hidden = !visible;
  }

  // ---- theme -------------------------------------------------------------------------------

  var themeToggle = byId("theme-toggle");

  function refreshThemeToggle() {
    themeToggle.textContent = document.documentElement.classList.contains("dark") ? "Light theme" : "Dark theme";
  }

  themeToggle.addEventListener("click", function () {
    var dark = document.documentElement.classList.toggle("dark");
    try {
      localStorage.setItem("theme", dark ? "dark" : "light");
    } catch (e) {
      /* the choice is not kept, that is all */
    }
    refreshThemeToggle();
  });
  refreshThemeToggle();

  // ---- editor ------------------------------------------------------------------------------

  var results = byId("results");
  var hasResults = false;

  var editor = FhirEditor.create(byId("editor"), {
    onSubmit: function () {
      validate();
    },
    onChange: function () {
      refreshSize();
      if (hasResults) {
        results.classList.add("is-stale");
        show(byId("results-stale"), true);
      }
    },
  });

  function refreshSize() {
    var doc = editor.view.state.doc;
    if (doc.length === 0) {
      byId("editor-size").textContent = "";
      return;
    }
    // Characters, not bytes: close enough for a hint and cheap for a large document.
    var size = doc.length < 1024 ? doc.length + " chars" : (doc.length / 1024).toFixed(1) + " K chars";
    byId("editor-size").textContent = size + ", " + doc.lines + " lines";
  }

  byId("example").addEventListener("click", function () {
    editor.setValue(EXAMPLE);
    editor.focus();
  });

  byId("clear").addEventListener("click", function () {
    editor.setValue("");
    editor.setIssues([]);
    editor.focus();
  });

  byId("format").addEventListener("click", function () {
    var text = editor.getValue();
    if (!text.trim()) return;
    try {
      editor.setValue(JSON.stringify(JSON.parse(text), null, 2) + "\n");
      editor.setIssues([]);
    } catch (e) {
      showAlert(byId("results-alert"), "destructive", "The text is not valid JSON", e.message);
    }
  });

  byId("open-file").addEventListener("click", function () {
    byId("file").click();
  });

  byId("file").addEventListener("change", function (event) {
    var file = event.target.files[0];
    if (!file) return;
    file.text().then(function (text) {
      editor.setValue(text);
      editor.setIssues([]);
      event.target.value = "";
    });
  });

  // ---- validation --------------------------------------------------------------------------

  var form = byId("params");
  var validateButton = byId("validate");
  var issues = [];

  form.addEventListener("submit", function (event) {
    event.preventDefault();
    validate();
  });

  /** A request id for the trace and the log of the service; shown next to the result. */
  function newRequestId() {
    var bytes = new Uint8Array(12);
    crypto.getRandomValues(bytes);
    return Array.prototype.map
      .call(bytes, function (b) {
        return ("0" + b.toString(16)).slice(-2);
      })
      .join("");
  }

  function queryString() {
    var query = new URLSearchParams();
    ["profile", "level", "language", "tx", "strip-narrative"].forEach(function (name) {
      var field = byId(name);
      var value = field.value.trim();
      if (value && !field.disabled) query.set(name, value);
    });
    var text = query.toString();
    return text ? "?" + text : "";
  }

  function validate() {
    if (validateButton.disabled) return;
    var text = editor.getValue();
    if (!text.trim()) {
      showAlert(byId("results-alert"), "destructive", "Nothing to validate", "Paste a FHIR resource into the editor first.");
      editor.focus();
      return;
    }

    var requestId = newRequestId();
    var started = performance.now();
    validateButton.disabled = true;
    validateButton.textContent = "Validating...";

    fetch("$validate" + queryString(), {
      method: "POST",
      headers: {
        "Content-Type": "application/fhir+json",
        Accept: "application/fhir+json",
        "X-Request-Id": requestId,
      },
      body: text,
    })
      .then(function (response) {
        return response.text().then(function (body) {
          renderResponse(response, body, performance.now() - started, response.headers.get("X-Request-Id") || requestId);
        });
      })
      .catch(function (error) {
        clearResults();
        showAlert(byId("results-alert"), "destructive", "The service could not be reached", String(error.message || error));
      })
      .then(function () {
        validateButton.disabled = false;
        validateButton.textContent = "Validate";
      });
  }

  function extensionValue(issue, name) {
    var found = (issue.extension || []).filter(function (extension) {
      return extension.url === EXTENSION + name;
    })[0];
    if (!found) return null;
    var keys = Object.keys(found).filter(function (key) {
      return key.indexOf("value") === 0;
    });
    return keys.length ? found[keys[0]] : null;
  }

  function toIssue(issue) {
    var details = issue.details && issue.details.text;
    var line = Number(extensionValue(issue, "issue-line")) || 0;
    var col = Number(extensionValue(issue, "issue-col")) || 0;
    return {
      severity: SEVERITY_ORDER.indexOf(issue.severity) >= 0 ? issue.severity : "information",
      type: issue.code || "",
      message: details || issue.diagnostics || "",
      diagnostics: details && issue.diagnostics ? issue.diagnostics : "",
      location: (issue.expression || issue.location || []).join(", "),
      line: line,
      col: col,
      messageId: extensionValue(issue, "message-id") || "",
    };
  }

  function clearResults() {
    hasResults = false;
    issues = [];
    results.classList.remove("is-stale");
    ["results-empty", "results-alert", "results-summary", "results-stale", "results-filters", "results-table", "results-raw"].forEach(
      function (id) {
        show(byId(id), false);
      },
    );
    editor.setIssues([]);
  }

  function renderResponse(response, body, elapsedMs, requestId) {
    clearResults();
    hasResults = true;

    var outcome = null;
    try {
      outcome = JSON.parse(body);
    } catch (e) {
      /* handled below */
    }
    byId("results-raw-text").textContent = outcome ? JSON.stringify(outcome, null, 2) : body;
    show(byId("results-raw"), body.length > 0);

    byId("results-meta").textContent =
      "HTTP " + response.status + " \u00b7 " + Math.round(elapsedMs) + " ms \u00b7 request id " + requestId;
    show(byId("results-summary"), true);

    if (!outcome || outcome.resourceType !== "OperationOutcome") {
      byId("results-counts").replaceChildren();
      showAlert(
        byId("results-alert"),
        "destructive",
        "Unexpected response (HTTP " + response.status + ")",
        "The service did not return an OperationOutcome. See the response below.",
      );
      return;
    }

    issues = (outcome.issue || []).map(toIssue);
    var counts = { error: 0, warning: 0, information: 0 };
    issues.forEach(function (issue) {
      counts[issue.severity === "fatal" ? "error" : issue.severity]++;
    });

    if (!response.ok) {
      // 4xx / 5xx: the request itself was not processed (bad parameter, overload, ...).
      var title = response.status === 503 ? "The service is busy" : "The request was not processed";
      showAlert(byId("results-alert"), "destructive", title + " (HTTP " + response.status + ")", "The reason is in the table below.");
    }

    // Only the placeholder issue of a clean result: nothing to put into a table.
    var clean =
      response.ok && counts.error === 0 && counts.warning === 0 && issues.length <= 1 && (!issues[0] || !issues[0].location);
    var verdict = !response.ok
      ? element("span", { class: "badge sev sev-error" }, ["Not processed"])
      : counts.error > 0
        ? element("span", { class: "badge sev sev-error" }, ["Invalid"])
        : element("span", { class: "badge sev sev-ok" }, ["Valid"]);
    byId("results-counts").replaceChildren(
      verdict,
      element("span", { class: "muted" }, [
        clean
          ? "No issues found."
          : plural(counts.error, "error") + ", " + plural(counts.warning, "warning") + ", " + counts.information + " information",
      ]),
    );
    if (clean) return;

    show(byId("results-filters"), issues.length > 1);
    show(byId("results-table"), true);
    renderRows();

    editor.setIssues(
      issues
        .filter(function (issue) {
          return issue.line > 0;
        })
        .map(function (issue) {
          return {
            line: issue.line,
            col: issue.col,
            severity: issue.severity === "information" ? "info" : issue.severity === "warning" ? "warning" : "error",
            message: issue.message,
          };
        }),
    );
  }

  function plural(count, word) {
    return count + " " + word + (count === 1 ? "" : "s");
  }

  function renderRows() {
    var visible = {
      fatal: byId("show-error").checked,
      error: byId("show-error").checked,
      warning: byId("show-warning").checked,
      information: byId("show-information").checked,
    };
    var needle = byId("filter-text").value.trim().toLowerCase();
    var rows = issues
      .filter(function (issue) {
        if (!visible[issue.severity]) return false;
        if (!needle) return true;
        return (issue.message + " " + issue.location + " " + issue.messageId + " " + issue.type).toLowerCase().indexOf(needle) >= 0;
      })
      .map(function (issue) {
        var extra = [issue.diagnostics, issue.messageId].filter(Boolean);
        var position = issue.line > 0 ? issue.line + ":" + issue.col : "";
        var row = element("tr", { class: position ? "has-position" : null, tabindex: position ? "0" : null, title: position ? "Show in the editor" : null }, [
          element("td", {}, [element("span", { class: "badge sev sev-" + issue.severity }, [issue.severity])]),
          element("td", { class: "col-message" }, [
            issue.message,
            extra.length ? element("span", { class: "issue-extra" }, [extra.join(" \u00b7 ")]) : null,
          ]),
          element("td", { class: "col-location" }, [issue.location]),
          element("td", { class: "col-line" }, [position ? element("span", { class: "line-link" }, [position]) : ""]),
          element("td", { class: "col-type" }, [issue.type]),
        ]);
        if (position) {
          var go = function () {
            editor.goTo(issue.line, issue.col);
          };
          row.addEventListener("click", function () {
            // Selecting text in a row must not move the cursor away.
            if (!String(window.getSelection())) go();
          });
          row.addEventListener("keydown", function (event) {
            if (event.key === "Enter") go();
          });
        }
        return row;
      });
    if (!rows.length) {
      rows = [element("tr", {}, [element("td", { colspan: "5", class: "muted" }, ["No issue matches the filter."])])];
    }
    byId("results-body").replaceChildren.apply(byId("results-body"), rows);
  }

  ["show-error", "show-warning", "show-information"].forEach(function (id) {
    byId(id).addEventListener("change", renderRows);
  });
  byId("filter-text").addEventListener("input", renderRows);

  function showAlert(container, variant, title, text) {
    container.replaceChildren(
      element("div", { class: "alert", "data-variant": variant, role: "alert" }, [
        element("h3", {}, [title]),
        text ? element("section", {}, [text]) : null,
      ]),
    );
    show(container, true);
    show(byId("results-empty"), false);
  }

  // ---- about -------------------------------------------------------------------------------

  function fact(list, name, value) {
    list.appendChild(element("dt", {}, [name]));
    list.appendChild(element("dd", {}, [typeof value === "string" || value instanceof Node ? value : String(value)]));
  }

  function loadAbout() {
    var facts = byId("about-facts");
    var health = element("span", { class: "muted" }, ["unknown"]);

    fetch("actuator/info", { headers: { Accept: "application/json" } })
      .then(function (response) {
        if (!response.ok) throw new Error("HTTP " + response.status);
        return response.json();
      })
      .then(function (info) {
        var validator = info.validator || {};
        var build = info.build || {};
        var version = validator.appVersion || build.version || "";

        if (version) {
          byId("header-version").textContent = "v" + version;
          show(byId("header-version"), true);
        }
        if (validator.fhirVersion) {
          byId("header-fhir").textContent = "FHIR " + validator.fhirVersion;
          show(byId("header-fhir"), true);
        }

        facts.replaceChildren();
        fact(facts, "Service", (build.name || "validator-service") + " " + version);
        fact(facts, "Status", health);
        fact(facts, "FHIR release", validator.fhirVersion || "unknown");
        fact(facts, "HL7 validator core", validator.hapiValidatorVersion || "unknown");
        fact(facts, "Validation engines in the pool", validator.poolSize != null ? validator.poolSize : "unknown");
        fact(facts, "Terminology server", validator.terminologyServer || "none (terminology validation is off)");

        var packages = validator.implementationGuides || [];
        byId("about-packages").replaceChildren.apply(
          byId("about-packages"),
          packages.length
            ? packages.map(function (name) {
                return element("li", {}, [name]);
              })
            : [element("li", {}, ["none"])],
        );

        if (!validator.terminologyServer) {
          byId("tx").disabled = true;
          show(byId("tx-hint"), true);
        }
      })
      .catch(function (error) {
        showAboutError("The information about the service could not be loaded: " + (error.message || error));
      });

    fetch("actuator/health", { headers: { Accept: "application/json" } })
      .then(function (response) {
        return response.json();
      })
      .then(function (body) {
        var up = body.status === "UP";
        health.className = "badge sev " + (up ? "sev-ok" : "sev-error");
        health.textContent = body.status || "unknown";
      })
      .catch(function () {
        /* the status stays unknown */
      });
  }

  function showAboutError(text) {
    var container = byId("about-alert");
    container.replaceChildren(element("div", { class: "alert", "data-variant": "destructive", role: "alert" }, [element("h3", {}, [text])]));
    show(container, true);
  }

  loadAbout();
  editor.focus();
})();
