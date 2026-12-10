const platform = document.getElementById("launcher-platform");
const computerChoice = document.getElementById("computer-choice");
const downloadLink = document.getElementById("launcher-download");
const followup = document.getElementById("launcher-followup");
const guideLink = followup.querySelector("a");
const device = navigator.userAgentData?.platform || navigator.platform || "";
const mobile = navigator.userAgentData?.mobile || /Android|iPhone|iPad|iPod|Windows Phone/i.test(navigator.userAgent)
    || (/^Mac/i.test(device) && navigator.maxTouchPoints > 1);

if (!mobile && /^Win/i.test(device)) platform.value = "windows";
if (!mobile && /^Mac/i.test(device)) platform.value = "mac";

function updateDownload() {
    const option = platform.selectedOptions[0];
    downloadLink.href = option.dataset.zip || "/launcher-guide.html";
    downloadLink.toggleAttribute("download", Boolean(option.dataset.zip));
    downloadLink.textContent = option.dataset.zip ? `Download for ${option.text}` : "Download launcher";
    computerChoice.querySelector("summary").textContent = option.value ? "Not the right platform?" : "Choose your platform";
    computerChoice.open = !option.value;
    guideLink.hash = option.value;
    followup.hidden = true;
}

downloadLink.removeAttribute("target");
updateDownload();
computerChoice.hidden = false;
platform.addEventListener("change", () => {
    updateDownload();
    if (platform.value) downloadLink.focus();
});
downloadLink.addEventListener("click", event => {
    if (!platform.value) {
        event.preventDefault();
        computerChoice.open = true;
        platform.focus();
        platform.reportValidity();
        return;
    }
    followup.hidden = false;
    window.open(guideLink.href, "_blank", "popup,noopener,width=560,height=620");
});
