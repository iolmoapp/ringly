// Browser WebSocket shim so @getpaseo/client bundles cleanly without Node's ws package.
const BrowserWebSocket = globalThis.WebSocket;
export default BrowserWebSocket;
export { BrowserWebSocket as WebSocket };
