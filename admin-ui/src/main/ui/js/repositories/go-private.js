import { showToast } from "../controls/toast.js";
import { editingRepositoryName, repositoryFormMode } from "./form.js";
import { currentRecipe } from "./recipes.js";
import { responseErrorMessage } from "../shell/http.js";

let loaded = false;
const $ = (id) => document.getElementById(id);
const t = (value) => window.kkrepoI18n?.text(value) ?? value;

function url(name, suffix = "") {
  return `/internal/repositories/${encodeURIComponent(name)}/go-private${suffix}`;
}

function refreshGoPrivateControls() {
  const recipe = currentRecipe();
  $("repository-go-private-fields").hidden =
    !(recipe?.format === "go" && recipe?.type === "PROXY" && repositoryFormMode === "edit");
}

function refreshAuthFields() {
  const method = $("repository-go-private-auth").value;
  document.querySelectorAll("#repository-go-private-fields [data-go-auth]").forEach((field) => {
    field.hidden = field.dataset.goAuth !== method;
  });
}

function formValues() {
  return {
    enabled: $("repository-go-private-enabled").checked,
    patterns: $("repository-go-private-patterns").value,
    authMethod: $("repository-go-private-auth").value,
    sshPrivateKey: $("repository-go-private-key").value,
    sshConfig: $("repository-go-private-ssh-config").value,
    gitConfig: $("repository-go-private-git-config").value,
    sshKnownHosts: $("repository-go-private-known-hosts").value,
    insecureHostKey: $("repository-go-private-insecure").checked,
    httpsUsername: $("repository-go-private-https-username").value,
    httpsToken: $("repository-go-private-https-token").value
  };
}

async function loadGoPrivate(name = editingRepositoryName) {
  if (!name) return;
  loaded = false;
  $("repository-go-private-test-result").textContent = "";
  try {
    const response = await fetch(url(name));
    if (!response.ok) throw new Error(await responseErrorMessage(response));
    const view = await response.json();
    $("repository-go-private-enabled").checked = !!view.enabled;
    $("repository-go-private-patterns").value = view.patterns || "";
    $("repository-go-private-auth").value = view.authMethod === "HTTPS" ? "HTTPS" : "SSH";
    refreshAuthFields();
    $("repository-go-private-ssh-config").value = view.sshConfig || "";
    $("repository-go-private-git-config").value = view.gitConfig || "";
    $("repository-go-private-known-hosts").value = view.sshKnownHosts || "";
    $("repository-go-private-insecure").checked = !!view.insecureHostKey;
    $("repository-go-private-https-username").value = view.httpsUsername || "";
    $("repository-go-private-unavailable").hidden = view.available !== false;
    $("repository-go-private-key").value = "";
    $("repository-go-private-https-token").value = "";
    $("repository-go-private-key-state").textContent = t(view.sshKeySet ? "(stored)" : "(not set)");
    $("repository-go-private-token-state").textContent = t(view.httpsTokenSet ? "(stored)" : "(not set)");
    loaded = true;
  } catch (error) {
    showToast(error.message || t("Unable to load private module settings."), "error");
  }
}

// Saved together with the repository form; skipped when the settings were never loaded.
async function saveGoPrivate() {
  if (!loaded || $("repository-go-private-fields").hidden) return;
  const response = await fetch(url(editingRepositoryName), {
    method: "PUT",
    headers: { "Content-Type": "application/json" },
    body: JSON.stringify(formValues())
  });
  if (!response.ok) throw new Error(await responseErrorMessage(response));
}

// Tests the settings in the form (not yet saved) against one module.
async function testGoPrivate() {
  const result = $("repository-go-private-test-result");
  const button = $("repository-go-private-test");
  const module = $("repository-go-private-test-module").value.trim();
  if (!module) {
    result.textContent = t("Enter a module path to test.");
    return;
  }
  button.disabled = true;
  result.textContent = t("Testing connection…");
  try {
    const response = await fetch(url(editingRepositoryName, "/test"), {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify({ ...formValues(), enabled: true, module })
    });
    if (!response.ok) throw new Error(await responseErrorMessage(response));
    const test = await response.json();
    const versions = test.versions?.length ? ` (${test.versions.slice(-5).join(", ")})` : "";
    result.textContent = `${test.ok ? "✓" : "✗"} ${t(test.message)}${versions} · ${test.durationMs} ms`;
  } catch (error) {
    result.textContent = `✗ ${error.message}`;
  } finally {
    button.disabled = false;
  }
}

function bindGoPrivateEvents() {
  $("repository-go-private-test").addEventListener("click", testGoPrivate);
  $("repository-go-private-auth").addEventListener("change", refreshAuthFields);
}

export { bindGoPrivateEvents, loadGoPrivate, refreshGoPrivateControls, saveGoPrivate };
