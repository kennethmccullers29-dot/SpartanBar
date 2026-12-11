package com.ken1dot.spartanbar;

import android.os.Bundle;

interface IShizukuCommandService {
    String run(String action, String argument) = 1;
    Bundle getTaskSnapshot(int taskId) = 2;
    Bundle takeTaskSnapshot(int taskId) = 3;
    void destroy() = 16777114;
}
