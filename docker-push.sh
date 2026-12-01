#!/bin/bash
docker build --no-cache -t rawanalkhalawi/predlock-extractor:v1.4 .
docker push rawanalkhalawi/predlock-extractor:v1.4
