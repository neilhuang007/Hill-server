const command = document.getElementById('command');
const button = document.getElementById('copy');
const feedback = document.getElementById('feedback');

button.hidden = false;
button.addEventListener('click', async () => {
    try {
        await navigator.clipboard.writeText(command.textContent);
        feedback.textContent = 'Copied. Return to Minecraft and paste it into chat.';
    } catch {
        command.focus();
        const range = document.createRange();
        range.selectNodeContents(command);
        const selection = window.getSelection();
        selection.removeAllRanges();
        selection.addRange(range);
        feedback.textContent = 'Command selected. Use your device’s Copy action, then paste into game chat.';
    }
});
