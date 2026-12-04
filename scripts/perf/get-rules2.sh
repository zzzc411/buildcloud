#!/bin/bash
curl -s -m 5 "http://127.0.0.1:8719/getRules?type=degrade"
echo ""
curl -s -m 5 "http://127.0.0.1:8719/getRules?type=flow"
echo ""
curl -s -m 5 "http://127.0.0.1:8719/basicInfo"
