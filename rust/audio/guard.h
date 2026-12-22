#include <stdlib.h>
// Codec errors must return to the caller instead of terminating the app.
void fn_evs_failure(int status);
#define exit(status) fn_evs_failure(status)
