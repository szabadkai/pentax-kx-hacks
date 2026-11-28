#!/bin/bash
# Run a shell command inside the kxsim distrobox: inbox.sh 'cmd ...'
exec distrobox enter kxsim -- bash -lc "$*"
