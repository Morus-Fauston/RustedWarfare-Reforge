"""Run local class filters in one build when they share a fixture, with the same receipts as CI."""
from pathlib import Path
import sys

sys.path.insert(0, str(Path(__file__).resolve().parents[1]/'ci'))
from public_batch import main

if __name__ == '__main__':
    main()
