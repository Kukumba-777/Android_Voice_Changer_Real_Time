"""Compatibility entry point for the old SpongeBob RVC export command."""

import sys

from export_rvc import main


if __name__ == "__main__":
    if len(sys.argv) == 1:
        sys.argv.extend(["SpongeBobSquarePants.pth", "SpongeBob.onnx"])
    main()
