#!/bin/bash
curl -s -m 5 "http://127.0.0.1:8719/gateway/getRules"
echo ""
echo ===
curl -s -m 5 "http://127.0.0.1:8719/getRules?type=gw-flow"
echo ""
echo ===
curl -s -m 5 "http://127.0.0.1:8719/getRules?type=param-flow"
