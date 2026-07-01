#!/bin/bash

# Define session name
SESSION="cmap"

tmux has-session -t $SESSION 2>/dev/null
if [ $? != 0 ]; then
    tmux new-session -d -s $SESSION

    tmux send-keys -t $SESSION "cd /root/cmap-project/cmap && /root/cmap-project/cmap/venv/bin/python app.py" Enter

    tmux new-window -t $SESSION -n "runner"
    tmux send-keys -t $SESSION:runner "cd /root/cmap-project/cmap && /root/cmap-project/cmap/venv/bin/python runner.py" Enter
fi