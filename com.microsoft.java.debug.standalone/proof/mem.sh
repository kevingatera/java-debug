#!/bin/sh
# Usage: mem.sh <container> <seconds>  -> prints "median_mib peak_mib n"
# Container cgroup usage minus inactive file, sampled every 0.5 s.
id=$(sudo -n docker inspect -f '{{.Id}}' "$1")
cg=/sys/fs/cgroup/system.slice/docker-$id.scope
n=$(( $2 * 2 ))
i=0
while [ $i -lt $n ]; do
  cur=$(cat $cg/memory.current)
  inact=$(awk '$1=="inactive_file"{print $2}' $cg/memory.stat)
  echo $(( cur - inact ))
  i=$((i+1)); sleep 0.5
done | sort -n | awk '{a[NR]=$1} END{m=(NR%2)?a[(NR+1)/2]:(a[NR/2]+a[NR/2+1])/2; printf "%.1f %.1f %d\n", m/1048576, a[NR]/1048576, NR}'
