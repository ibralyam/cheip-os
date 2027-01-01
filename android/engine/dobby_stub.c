/* Emulator test builds only: the hooks are reported as not installed. */
int DobbyHook(void *address, void *replace, void **origin) { return -1; }
int DobbyDestroy(void *address) { return -1; }
void *DobbySymbolResolver(const char *image, const char *symbol) { return 0; }
